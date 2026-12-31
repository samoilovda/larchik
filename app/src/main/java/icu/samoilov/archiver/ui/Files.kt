@file:OptIn(ExperimentalMaterial3Api::class)

package icu.samoilov.archiver.ui

import android.graphics.Bitmap
import android.media.ThumbnailUtils
import android.os.CancellationSignal
import android.util.LruCache
import android.util.Size
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.DriveFileMove
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import icu.samoilov.archiver.ArchiverModel
import icu.samoilov.archiver.Disk
import icu.samoilov.archiver.FileActions
import icu.samoilov.archiver.Preview
import icu.samoilov.archiver.R
import icu.samoilov.archiver.Storage
import icu.samoilov.archiver.Trash
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val seconds = DateTimeFormatter.ofPattern("dd.MM.yy HH:mm:ss")
private fun toSeconds(time: Long): String = seconds.format(Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()))

private class FolderSize(val folders: Int, val files: Int, val bytes: Long, val free: Long)

/** A folder of the phone. While files are being carried or picked to compress it is the same folder with another bar below. */
@Composable
fun FilesScreen(model: ArchiverModel, folder: File, snackbar: @Composable () -> Unit) {
    val context = LocalContext.current
    val actions = model.actions
    val detailed = model.detailed
    val carried = actions.carried
    val search = actions.search
    val picking = model.choosing || model.selected.isNotEmpty()
    val top = folder == model.root && search == null && (model.choosing || model.selected.isEmpty())
    val cards = if (top) model.cards else emptyList()
    val files = if (search == null) model.files else search.found.orEmpty()
    var naming by remember { mutableStateOf(false) }
    Scaffold(
        topBar = {
            if (model.selected.isNotEmpty()) PickedBar(model, remember(files) { files.map { it.path } }) {
                val single = model.selected.singleOrNull()
                if (search != null && single != null && !model.choosing) IconButton({ model.reveal(File(single)) }) { Icon(Icons.Outlined.FolderOpen, stringResource(R.string.show_in_folder)) }
                if (model.choosing) OrderButton(model.order, model::sortBy)
            }
            else Bar(if (model.choosing) stringResource(R.string.choose_files) else model.title(folder), { model.back() }) {
                IconButton({ if (search == null) actions.startSearch() else actions.endSearch() }) { Icon(if (search == null) Icons.Outlined.Search else Icons.Outlined.SearchOff, stringResource(if (search == null) R.string.find else R.string.stop_finding)) }
                OrderButton(model.order, model::sortBy)
                DetailsButton(detailed, model::showDetails)
                if (!model.choosing) More {
                    item(R.string.new_folder, Icons.Outlined.CreateNewFolder) { naming = true }
                    if (carried == null) item(R.string.trash, Icons.Outlined.DeleteOutline) { actions.openTrash() }
                }
            }
        },
        bottomBar = {
            when {
                carried != null && !model.choosing -> CarryBar(actions, carried)
                model.selected.isNotEmpty() -> PickedActions(model)
                actions.thrown.isNotEmpty() -> Bottom { Undo(actions) }
            }
        },
        snackbarHost = snackbar,
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            if (search != null) SearchField(search.text, model.selected.isNotEmpty(), actions::find)
            else if (folder != model.root) Crumbs(generateSequence(model.up(folder), model::up).toList().asReversed().map { up -> model.title(up) to { model.browse(up, model.choosing) } })
            if (carried != null) Places(actions.places.filter { it != folder && it.isDirectory }, model)
            if (top && model.quick.isNotEmpty()) QuickFolders(model.quick) { model.browse(it, model.choosing) }
            if (detailed && search == null) {
                val total by produceState<FolderSize?>(null, folder, files) {
                    value = withContext(Dispatchers.IO) {
                        val (folders, plain) = files.partition { it.isDirectory }
                        FolderSize(folders.size, plain.size, plain.sumOf { it.length() }, folder.usableSpace)
                    }
                }
                total?.let {
                    Summary(listOf(stringResource(R.string.sum_folders, it.folders), stringResource(R.string.sum_files, it.files),
                        size(context, it.bytes), stringResource(R.string.free, size(context, it.free))).joinToString(" · "))
                }
            }
            if (actions.more != null && search != null) Row(Modifier.fillMaxWidth().padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.search_paused, files.size), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                TextButton(actions::continueSearch) { Text(stringResource(R.string.search_more)) }
            }
            if (search?.running == true) LinearProgressIndicator(Modifier.fillMaxWidth())
            when {
                files.isEmpty() && cards.isEmpty() -> if (search == null || search.text.isNotBlank() && !search.running) Nothing(stringResource(if (search == null) R.string.empty else R.string.not_found), Modifier)
                else -> key(folder, search?.text) {
                    val state = if (search == null) model.list(folder.path) else rememberLazyListState()
                    model.revealed?.let { wanted -> LaunchedEffect(wanted, files) { files.indexOf(wanted).takeIf { it >= 0 }?.let { model.revealed = null; state.scrollToItem(maxOf(0, cards.size + it - 2)) } } }
                    LazyColumn(Modifier.fillMaxSize(), state) {
                        items(cards, key = { it.folder.path }) { FileRow(it.name, true, stringResource(R.string.free, size(context, it.folder.usableSpace)), detailed = detailed, card = true) { model.browse(it.folder, model.choosing) } }
                        items(files, key = { it.path }) { file ->
                            // Out of the folder it lies in, a name says too little.
                            val where = if (search == null) null else file.parentFile!!.toRelativeString(folder).ifEmpty { null }
                            OneFile(model, file, where, files, picking, carried != null)
                        }
                    }
                }
            }
        }
    }
    if (naming) NameDialog(R.string.new_folder, "", { naming = false }, actions::newFolder)
}

/** Just thrown away, and one tap brings it back. */
@Composable
fun Undo(actions: FileActions) = Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
    Text(stringResource(R.string.in_trash, actions.thrown.size), Modifier.weight(1f))
    TextButton(actions::undo) { Text(stringResource(R.string.bring_back)) }
}

@Composable
private fun OneFile(model: ArchiverModel, file: File, where: String?, all: List<File>, picking: Boolean, carrying: Boolean) {
    val context = LocalContext.current
    val detailed = model.detailed
    val info by produceState<Triple<Boolean, Long, Long>?>(null, file, model.files) {
        value = withContext(Dispatchers.IO) { Triple(file.isDirectory, file.lastModified(), file.length()) }
    }
    val (folder, modified, length) = info ?: run { Spacer(Modifier.height(if (detailed) 44.dp else 60.dp)); return }
    // Folders are added up only while they are in sight.
    val facts by produceState<FileActions.Facts?>(null, file, detailed, modified) {
        value = if (detailed && (folder || Preview.isPicture(file.name))) reading.withPermit { model.actions.brief(file) } else null
    }
    val details = if (detailed) listOfNotNull(toSeconds(modified), facts?.dimensions, facts?.files?.let { pluralStringResource(R.plurals.files, it, it) }, where) else listOfNotNull(where, date(context, modified))
    val thumbnail = !detailed && !folder && (Preview.isPicture(file.name) || isVideo(file.name))
    FileRow(
        file.name, folder, details.joinToString(" · "), if (folder) facts?.let { number(it.size) } ?: model.weights[file]?.let { size(context, it) }.orEmpty() else if (detailed) number(length) else size(context, length),
        detailed = detailed, picked = if (picking && !carrying) model.isPicked(file.path) else null,
        onPick = if (carrying) null else ({ model.toggle(file.path) }),
        // The first one and the last one: everything between goes with them.
        onHold = if (carrying) null else ({ model.hold(file.path, all.map { it.path }) }),
        picture = if (thumbnail) ({ Thumbnail(file, modified) }) else null,
    ) { if (model.selected.isNotEmpty() && !carrying && !(model.choosing && folder)) model.toggle(file.path) else model.openFile(file) }
}

/** Not everything in sight at once: a fast scroll would start a hundred. */
private val reading = Semaphore(2)
private val thumbnails = object : LruCache<String, Bitmap>(12 shl 20) { override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount }
private fun isVideo(name: String) = Storage.mime(name).startsWith("video/")

@Composable
private fun Thumbnail(file: File, modified: Long) = key(file, modified) {
    val key = "${file.path}/$modified"
    val picture by produceState(thumbnails[key], key) {
        if (value == null) value = reading.withPermit {
            val signal = CancellationSignal()
            try {
                runInterruptible(Dispatchers.IO) { if (isVideo(file.name)) ThumbnailUtils.createVideoThumbnail(file, Size(SIDE, SIDE), signal) else ThumbnailUtils.createImageThumbnail(file, Size(SIDE, SIDE), signal) }.also { thumbnails.put(key, it) }
            } catch (e: CancellationException) { signal.cancel(); throw e } catch (_: Exception) { null } catch (_: OutOfMemoryError) { null }
        }
    }
    picture?.let { Image(it.asImageBitmap(), null, Modifier.size(40.dp).clip(RoundedCornerShape(8.dp)), contentScale = ContentScale.Crop) } ?: Tile(file.name, false, false, small = false, card = false)
}
private const val SIDE = 128

/** A menu behind three dots. */
class MoreScope(private val close: () -> Unit) {
    @Composable
    fun item(@StringRes label: Int, icon: ImageVector, act: () -> Unit) = DropdownMenuItem({ Text(stringResource(label)) }, { close(); act() }, leadingIcon = { Icon(icon, null) })
}
@Composable
fun More(items: @Composable MoreScope.() -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton({ open = true }) { Icon(Icons.Outlined.MoreVert, stringResource(R.string.more_actions)) }
        DropdownMenu(open, { open = false }) { MoreScope { open = false }.items() }
    }
}

@Composable
fun SearchField(text: String, picking: Boolean, change: (String) -> Unit) {
    val focus = remember { FocusRequester() }
    // Not when coming back to what has been found.
    LaunchedEffect(Unit) { if (text.isEmpty()) focus.requestFocus() }
    // The buttons for what is picked are behind the keyboard.
    val focused = LocalFocusManager.current
    LaunchedEffect(picking) { if (picking) focused.clearFocus() }
    OutlinedTextField(text, change, Modifier.fillMaxWidth().padding(16.dp, 4.dp).focusRequester(focus), placeholder = { Text(stringResource(R.string.find_hint)) }, singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = { focused.clearFocus() }))
}

/** Where files went before, one tap away. */
@Composable
private fun Places(places: List<File>, model: ArchiverModel) {
    if (places.isNotEmpty()) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp), Arrangement.spacedBy(8.dp)) {
        places.forEach { AssistChip({ model.browse(it) }, { Text(model.title(it), maxLines = 1) }) }
    }
}

@Composable
private fun CarryBar(actions: FileActions, carried: FileActions.Carried) = Bottom {
    val from = carried.files.map { it.parentFile }.distinct().singleOrNull()
    Text(carried.files.singleOrNull()?.name ?: stringResource(R.string.picked, carried.files.size), maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
    if (from != null) Text(stringResource(R.string.from, place(from)), Modifier.padding(bottom = 4.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.StartEllipsis)
    Buttons(
        { OutlinedButton(actions::dropCarried, it) { Text(stringResource(R.string.cancel)) } },
        { Button(actions::put, it) { Text(stringResource(if (carried.copy) R.string.copy_here else R.string.move_here)) } },
    )
}

@Composable
private fun PickedActions(model: ArchiverModel) = Bottom {
    val actions = model.actions
    val picked = model.selected
    val single = picked.singleOrNull()?.let(::File)
    var renaming by remember { mutableStateOf<File?>(null) }
    var erasing by remember { mutableStateOf(false) }
    if (!model.choosing) Row(Modifier.fillMaxWidth().padding(bottom = 4.dp), Arrangement.SpaceBetween) {
        Act(R.string.move, Icons.AutoMirrored.Outlined.DriveFileMove) { actions.carry(copy = false) }
        Act(R.string.copy, Icons.Outlined.ContentCopy) { actions.carry(copy = true) }
        Act(R.string.delete, Icons.Outlined.DeleteOutline, actions::throwAway)
        More {
            val files by produceState(false, picked) { value = withContext(Dispatchers.IO) { picked.all { File(it).isFile } } }
            if (files && picked.all(Storage::isArchive)) item(R.string.inside_archives, Icons.Outlined.Search, model::searchInside)
            if (files) item(R.string.share, Icons.Outlined.Share) { model.shareSelected() }
            if (!files || picked.size > ArchiverModel.SHARED) item(R.string.compress_share, Icons.Outlined.Share) { model.compressSelected(share = true) }
            if (single != null) item(R.string.rename, Icons.Outlined.DriveFileRenameOutline) { renaming = single }
            if (single != null) item(R.string.properties, Icons.Outlined.Info) { actions.properties = single }
            if (single != null && !single.isDirectory && !Storage.isArchive(single.name)) item(R.string.open_as_archive, Icons.Outlined.FolderZip) { model.openArchive(single) }
            item(R.string.erase, Icons.Outlined.DeleteForever) { erasing = true }
        }
    }
    if (!model.choosing && picked.all(Storage::isArchive)) Buttons(
        { OutlinedButton({ model.compressSelected() }, it) { Text(stringResource(R.string.compress, picked.size)) } },
        { Button(model::extractSelected, it) { Text(stringResource(R.string.extract_selected, picked.size)) } },
    ) else Button({ model.compressSelected() }, Modifier.fillMaxWidth()) { Text(stringResource(R.string.compress, picked.size)) }
    renaming?.let { file -> NameDialog(R.string.rename, file.name, { renaming = null }) { actions.rename(file, it) } }
    if (erasing) Sure(single?.let { stringResource(R.string.erase_one, it.name) } ?: stringResource(R.string.erase_sure, picked.size), R.string.erase, { erasing = false }, actions::eraseSelected)
}

/** A picture with a word under it: a bin is plain to all, an arrow over a folder is not. */
@Composable
fun RowScope.Act(@StringRes label: Int, icon: ImageVector, act: () -> Unit) = Column(
    Modifier.weight(1f).clip(RoundedCornerShape(8.dp)).clickable(role = Role.Button, onClick = act).heightIn(min = 48.dp).padding(4.dp), Arrangement.Center, Alignment.CenterHorizontally,
) {
    Icon(icon, null)
    Text(stringResource(label), style = MaterialTheme.typography.labelMedium, maxLines = 1, textAlign = TextAlign.Center)
}

@Composable
private fun Sure(title: String, @StringRes action: Int, close: () -> Unit, act: () -> Unit) = AlertDialog(
    onDismissRequest = close, title = { Text(title) }, text = { Text(stringResource(R.string.for_good)) },
    confirmButton = { TextButton({ close(); act() }) { Text(stringResource(action), color = MaterialTheme.colorScheme.error) } },
    dismissButton = { TextButton(close) { Text(stringResource(R.string.cancel)) } },
)

/** @param done says what is wrong with the name, or null when all is well */
@Composable
private fun NameDialog(@StringRes title: Int, name: String, close: () -> Unit, done: (String) -> String?) {
    // The name is picked and the extension is not: it is seldom what people want to change.
    var text by remember { mutableStateOf(TextFieldValue(name, TextRange(0, name.lastIndexOf('.').takeIf { it > 0 } ?: name.length))) }
    var wrong by remember { mutableStateOf<String?>(null) }
    val focus = remember { FocusRequester() }
    val go = { wrong = done(text.text.trim()); if (wrong == null) close() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    AlertDialog(
        onDismissRequest = close, title = { Text(stringResource(title)) },
        text = {
            OutlinedTextField(text, { text = it; wrong = null }, Modifier.focusRequester(focus), label = { Text(stringResource(R.string.name)) }, isError = wrong != null, supportingText = wrong?.let { { Text(it) } },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done), keyboardActions = KeyboardActions(onDone = { go() }))
        },
        confirmButton = { TextButton(go, enabled = text.text.isNotBlank()) { Text(stringResource(R.string.ok)) } },
        dismissButton = { TextButton(close) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
fun FileDialogs(model: ArchiverModel) {
    val actions = model.actions
    actions.askMerge?.let { ask ->
        AlertDialog(
            onDismissRequest = { ask.answer(null) },
            title = { Text(ask.names.singleOrNull()?.let { stringResource(R.string.merge_one, it) } ?: stringResource(R.string.merge_many, ask.names.size)) },
            text = { Text(stringResource(R.string.merge_text)) },
            confirmButton = { Column(horizontalAlignment = Alignment.End) {
                TextButton({ ask.answer(true) }) { Text(stringResource(R.string.merge)) }
                TextButton({ ask.answer(false) }) { Text(stringResource(R.string.keep_both)) }
                TextButton({ ask.answer(null) }) { Text(stringResource(R.string.cancel)) }
            } },
        )
    }
    actions.properties?.let { Properties(model, it) { actions.properties = null } }
}

@Composable
private fun Properties(model: ArchiverModel, file: File, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    val folder = remember(file) { file.isDirectory }
    val facts by produceState<FileActions.Facts?>(null, file) { value = model.actions.facts(file) }
    var sum by remember(file) { mutableStateOf<String?>(null) }
    var counting by remember(file) { mutableStateOf(false) }
    /** What came of comparing, and whether it is good news. */
    var verdict by remember(file) { mutableStateOf<Pair<String, Boolean>?>(null) }
    val count = { act: suspend () -> Unit -> counting = true; scope.launch { try { act() } catch (_: java.io.IOException) { sum = "—" }; counting = false }; Unit }
    AlertDialog(
        onDismissRequest = close, title = { Text(file.name, maxLines = 3, overflow = TextOverflow.MiddleEllipsis) },
        text = {
            SelectionContainer {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
                    Fact(R.string.path, file.path)
                    val context = LocalContext.current
                    facts.let { known ->
                        if (known == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                        else {
                            Fact(R.string.size, stringResource(R.string.bytes, size(context, known.size), number(known.size)))
                            known.files?.let { Fact(R.string.inside, pluralStringResource(R.plurals.files, it, it)) }
                            known.packed?.let { Fact(R.string.inside, pluralStringResource(R.plurals.files, it, it)) }
                            known.dimensions?.let { Fact(R.string.dimensions, it) }
                            known.encoding?.let { Fact(R.string.encoding, it) }
                            if (known.locked) Text(stringResource(R.string.locked))
                        }
                    }
                    Fact(R.string.modified, toSeconds(remember(file) { file.lastModified() }))
                    if (!folder) {
                        Fact(R.string.kind, Storage.mime(file.name))
                        val words = LocalResources.current
                        sum?.let { Fact(R.string.sha256, it) }
                        verdict?.let { (text, good) -> Text(text, color = if (good) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.error) }
                        if (counting) Text(stringResource(R.string.counting), color = MaterialTheme.colorScheme.onSurfaceVariant)
                        else Column {
                            sum?.let { counted -> TextButton({ model.actions.copy(counted) }, contentPadding = PaddingValues(0.dp)) { Text(stringResource(R.string.copy_sum)) } }
                                ?: TextButton({ count { sum = model.actions.sum(file, "SHA-256") } }, contentPadding = PaddingValues(0.dp)) { Text(stringResource(R.string.count_sum)) }
                            TextButton({
                                val copied = model.actions.copiedSum()
                                if (copied == null) verdict = words.getString(R.string.no_sum) to false
                                else count {
                                    val own = model.actions.sum(file, copied.algorithm)
                                    verdict = if (own == copied.value) words.getString(R.string.sums_match, copied.algorithm) to true else words.getString(R.string.sums_differ, copied.algorithm) to false
                                }
                            }, contentPadding = PaddingValues(0.dp)) { Text(stringResource(R.string.compare_sum)) }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(close) { Text(stringResource(R.string.ok)) } },
    )
}

@Composable
private fun Fact(@StringRes label: Int, value: String) = Column {
    Text(stringResource(label), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Text(value, style = MaterialTheme.typography.bodyMedium, fontFamily = if (label == R.string.sha256 || label == R.string.path) FontFamily.Monospace else null)
}

@Composable
fun TrashScreen(model: ArchiverModel, snackbar: @Composable () -> Unit) {
    val context = LocalContext.current
    val actions = model.actions
    val thrown = actions.trash.orEmpty()
    var picked by remember { mutableStateOf(emptySet<File>()) }
    var erasing by remember { mutableStateOf(false) }
    val chosen = thrown.filter { it.item in picked }
    val now = remember { System.currentTimeMillis() }
    // How much room it takes is the first thing people ask of a trash.
    val sizes by produceState(emptyMap<File, Long>(), thrown) { val all = HashMap<File, Long>(); thrown.forEach { all[it.item] = actions.brief(it.item).size; value = all.toMap() } }
    Scaffold(
        topBar = { Bar(stringResource(R.string.trash), { model.back() }) },
        bottomBar = {
            if (thrown.isNotEmpty()) Bottom {
                Buttons(
                    { OutlinedButton({ erasing = true }, it) { Text(stringResource(if (chosen.isEmpty()) R.string.empty_trash else R.string.erase)) } },
                    { Button({ actions.bringBack(chosen); picked = emptySet() }, it, enabled = chosen.isNotEmpty()) { Text(stringResource(R.string.bring_back)) } },
                )
            }
        },
        snackbarHost = snackbar,
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            if (thrown.isEmpty()) Nothing(stringResource(R.string.trash_empty, Trash.DAYS), Modifier)
            else {
                Text(stringResource(R.string.trash_holds, size(context, sizes.values.sum()), Trash.DAYS), Modifier.padding(16.dp, 8.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                LazyColumn(Modifier.fillMaxSize()) {
                    items(thrown, key = { it.item.path }) { one ->
                        val toggle = { picked = if (one.item in picked) picked - one.item else picked + one.item }
                        FileRow(
                            one.item.name, one.item.isDirectory, stringResource(R.string.trash_from, place(one.storage.resolve(one.from).parentFile!!), one.daysLeft(now)), sizes[one.item]?.let { size(context, it) }.orEmpty(),
                            detailed = model.detailed, picked = if (picked.isEmpty()) null else one.item in picked, onPick = toggle, onClick = toggle,
                        )
                    }
                }
            }
        }
    }
    if (erasing) Sure(
        if (chosen.isEmpty()) stringResource(R.string.empty_sure) else chosen.singleOrNull()?.let { stringResource(R.string.erase_one, it.item.name) } ?: stringResource(R.string.erase_sure, chosen.size),
        if (chosen.isEmpty()) R.string.empty_trash else R.string.erase, { erasing = false },
    ) { actions.erase(chosen.ifEmpty { thrown }); picked = emptySet() }
}
