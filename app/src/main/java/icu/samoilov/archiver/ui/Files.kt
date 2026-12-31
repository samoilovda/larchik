@file:OptIn(ExperimentalMaterial3Api::class)

package icu.samoilov.archiver.ui

import android.graphics.Bitmap
import android.media.ThumbnailUtils
import android.os.CancellationSignal
import android.util.LruCache
import android.util.Size
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.round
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
import icu.samoilov.archiver.FileInfo
import icu.samoilov.archiver.FolderPage
import icu.samoilov.archiver.Panel
import icu.samoilov.archiver.Preview
import icu.samoilov.archiver.R
import icu.samoilov.archiver.Storage
import icu.samoilov.archiver.Trash
import icu.samoilov.archiver.install.appFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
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

@Composable
internal fun FilesTop(model: ArchiverModel, tight: Boolean, switch: @Composable () -> Unit, frame: Frame) {
    val folder = model.folder ?: return
    val actions = model.actions
    val search = actions.search
    val files = if (search == null) model.files else search.found.orEmpty()
    val detailed = model.detailed
    val carried = actions.carried
    val keys = LocalKeys.current
    if (model.selected.isNotEmpty()) PickedBar(model, remember(files) { files.map { it.path } }) {
        switch()
        val single = model.selected.singleOrNull()
        if (search != null && single != null && !model.choosing) IconButton({ model.reveal(File(single)) }) { Icon(Icons.Outlined.FolderOpen, stringResource(R.string.show_in_folder)) }
        if (model.choosing) OrderButton(model.order, model::sortBy)
    }
    else frame(if (model.choosing) stringResource(R.string.choose_files) else model.title(folder), above(model, folder)) {
        switch()
        IconButton({ if (search == null) actions.startSearch() else actions.endSearch() }) { Icon(if (search == null) Icons.Outlined.Search else Icons.Outlined.SearchOff, stringResource(if (search == null) R.string.find else R.string.stop_finding)) }
        OrderButton(model.order, model::sortBy)
        if (!tight) DetailsButton(detailed, model::showDetails)
        if (!model.choosing) More {
            item(R.string.new_folder, Icons.Outlined.CreateNewFolder) { keys.naming = "" }
            if (carried == null) item(R.string.trash, Icons.Outlined.DeleteOutline) { actions.openTrash() }
            item(R.string.room, Icons.Outlined.DataUsage) { model.tools.room(folder) }
            item(R.string.twins_find, Icons.Outlined.FileCopy) { model.tools.twins(folder) }
            if (tight) rest(model)
        }
    }
}

private fun above(model: ArchiverModel, folder: File) =
    generateSequence(model.up(folder), model::up).toList().asReversed().map { up -> model.title(up) to { model.browse(up, model.choosing) } }

@Composable
internal fun FilesBottom(model: ArchiverModel, wide: Boolean) {
    val actions = model.actions
    val carried = actions.carried
    when {
        carried != null && !model.choosing -> CarryBar(actions, carried)
        model.selected.isNotEmpty() -> PickedActions(model, wide)
        actions.thrown.isNotEmpty() -> Bottom { Undo(actions) }
    }
}

@Composable
internal fun FileList(model: ArchiverModel, panel: Panel, crumbs: Boolean, drag: Drag) {
    val at = panel.folder ?: return
    val held = remember { arrayOf<Pair<File, FolderPage>?>(null) }
    val unread = panel.page.files == null && panel.search == null
    val before = if (unread && !slow(at, HOLD)) held[0] else null
    SideEffect { if (!unread) held[0] = at to panel.page }
    val folder = before?.first ?: at
    val page = before?.second ?: panel.page
    val context = LocalContext.current
    val actions = model.actions
    val detailed = model.detailed
    val carried = actions.carried
    val search = panel.search
    val picking = panel.choosing || panel.selected.isNotEmpty()
    val top = folder == model.root && search == null && (panel.choosing || panel.selected.isEmpty())
    val cards = if (top) model.cards else emptyList()
    val read = if (search == null) page.files else search.found
    val files = read.orEmpty()
    val info = search?.info ?: page.info
    if (search != null) SearchField(search.text, panel.selected.isNotEmpty(), panel === model.active, { model.activate(panel) }) { model.activate(panel); actions.find(panel, it) }
    else if (crumbs && folder != model.root) Crumbs(above(model, folder))
    if (carried != null && panel === model.active) {
        val places by produceState(emptyList<File>(), actions.places, folder) {
            value = withContext(Dispatchers.IO) { actions.places.filter { it != folder && it.isDirectory } }
        }
        Places(places, model)
    }
    if (top && !LocalCompact.current && model.quick.isNotEmpty()) QuickFolders(model.quick) { model.activate(panel); model.browse(it, model.choosing) }
    if (detailed && search == null && page.free != null) {
        Summary(listOf(stringResource(R.string.sum_folders, page.folders), stringResource(R.string.sum_files, files.size - page.folders),
            size(context, page.bytes), stringResource(R.string.free, size(context, page.free))).joinToString(" · "))
    }
    if (panel.more != null && search != null) Row(Modifier.fillMaxWidth().padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.search_paused, files.size), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
        TextButton({ model.activate(panel); actions.continueSearch() }) { Text(stringResource(R.string.search_more)) }
    }
    if (search?.running == true || search == null && read == null) SlowRead(search?.text ?: folder)
    if (read.isNullOrEmpty() && cards.isEmpty()) SideEffect { drag.state = null }
    when {
        read == null -> Unit
        files.isEmpty() && cards.isEmpty() -> if (search?.running != true) Nothing(stringResource(if (search == null) R.string.empty else R.string.not_found), Modifier)
        else -> key(folder, search?.text) {
            val state = if (search == null) panel.list(folder.path) else panel.list("search")
            val paths = remember(files) { paths(files.size) { files[it].path } }
            val list = keyList(model, panel, if (search == null) folder.path else panel.listKey, state, paths, { cards.size + it }) {
                model.openFile(files[it])
            }
            LazyColumn(with(drag) { Modifier.fillMaxSize().track(state) }, state) {
                items(cards, key = { it.folder.path }) { card ->
                    Box(Modifier.dropHighlight(drag.target == card.folder)) {
                        FileRow(card.name, true, stringResource(R.string.free, size(context, card.free)), detailed = detailed, card = true) { model.activate(panel); model.browse(card.folder, model.choosing) }
                    }
                }
                items(files, key = { it.path }) { file ->
                    // Out of the folder it lies in, a name says too little.
                    val where = if (search == null) null else file.parentFile!!.toRelativeString(folder).ifEmpty { null }
                    Box(Modifier.dropHighlight(drag.target == file)) {
                        OneFile(model, panel, file, info.getValue(file), where, list, picking, carried != null)
                    }
                }
            }
        }
    }
}

@Composable
private fun Modifier.dropHighlight(on: Boolean) = if (on) border(3.dp, MaterialTheme.colorScheme.tertiary) else this

/** Just thrown away, and one tap brings it back. */
@Composable
fun Undo(actions: FileActions) = Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
    Text(stringResource(R.string.in_trash, actions.thrown.size), Modifier.weight(1f))
    TextButton(actions::undo) { Text(stringResource(R.string.bring_back)) }
}

@Composable
private fun OneFile(model: ArchiverModel, panel: Panel, file: File, info: FileInfo, where: String?, list: KeyList, picking: Boolean, carrying: Boolean) {
    val context = LocalContext.current
    val detailed = model.detailed
    val keys = LocalKeys.current
    val folder = info.folder
    val modified = info.modified
    // Folders are added up only while they are in sight.
    val facts by key(info, detailed) { produceState<FileActions.Facts?>(null) {
        if (detailed && (folder || Preview.isPicture(file.name))) value = reading.withPermit { model.actions.brief(file) }
    } }
    val details = if (detailed) listOfNotNull(toSeconds(modified), facts?.dimensions, facts?.files?.let { pluralStringResource(R.plurals.files, it, it) }, where) else listOfNotNull(where, date(context, modified))
    val thumbnail = !detailed && !folder && (Preview.isPicture(file.name) || isVideo(file.name))
    FileRow(
        file.name, folder, details.joinToString(" · "), size = if (folder) facts?.let { number(it.size) } ?: panel.weights[file]?.let { size(context, it) }.orEmpty() else if (detailed) number(info.size) else size(context, info.size),
        modifier = Modifier.row(list, model, file.path), detailed = detailed, picked = if (picking && !carrying) panel.isPicked(file.path) else null,
        onPick = if (carrying) null else ({ model.activate(panel); model.toggle(file.path) }),
        // The first one and the last one: everything between goes with them.
        onHold = if (carrying) null else ({ model.activate(panel); model.hold(file.path, list.paths) }),
        picture = if (thumbnail) ({ Thumbnail(file, modified) }) else null,
    ) { model.activate(panel); if (model.selected.isNotEmpty() && !carrying && (!keys.mouse || panel.choosing) && !(model.choosing && folder)) model.toggle(file.path) else model.openFile(file) }
}

/** Not everything in sight at once: a fast scroll would start a hundred. */
private val reading = Semaphore(2)
private val thumbnails = object : LruCache<String, Bitmap>(12 shl 20) { override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount }
private fun isVideo(name: String) = Storage.mime(name).startsWith("video/")

@Composable
internal fun Thumbnail(file: File, modified: Long) = key(file, modified) {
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
fun SearchField(text: String, picking: Boolean, active: Boolean = true, activate: () -> Unit = {}, change: (String) -> Unit) {
    val focus = remember { FocusRequester() }
    val keys = LocalKeys.current
    if (active) DisposableEffect(focus) {
        keys.search = focus
        onDispose { if (keys.search === focus) keys.search = null }
    }
    DisposableEffect(focus) { onDispose { if (keys.field === focus) keys.field = null } }
    // Not when coming back to what has been found.
    LaunchedEffect(Unit) { if (active && text.isEmpty()) focus.requestFocus() }
    // The buttons for what is picked are behind the keyboard.
    val focused = LocalFocusManager.current
    LaunchedEffect(picking, active) { if ((picking || !active) && keys.field === focus) focused.clearFocus() }
    OutlinedTextField(text, change, Modifier.fillMaxWidth().padding(16.dp, 4.dp).focusRequester(focus).onFocusChanged {
        if (it.isFocused) { keys.field = focus; activate() } else if (keys.field === focus) keys.field = null
    }, placeholder = { Text(stringResource(R.string.find_hint)) }, singleLine = true,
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
private fun PickedActions(model: ArchiverModel, wide: Boolean) = Bottom {
    val actions = model.actions
    val picked = model.selected
    val single = picked.singleOrNull()?.let(::File)
    val keys = LocalKeys.current
    var erasing by remember { mutableStateOf(false) }
    val compact = wide && !largeText()
    val compress = RowAction(R.string.compress_now, Icons.Outlined.FolderZip) { model.compressSelected() }
    val extract = RowAction(R.string.extract_all, Icons.Outlined.Unarchive, act = model::extractSelected)
    val archives = !model.choosing && picked.all(Storage::isArchive)
    if (!model.choosing) {
        val primary = listOf(
            RowAction(R.string.move, Icons.AutoMirrored.Outlined.DriveFileMove) { actions.carry(copy = false) },
            RowAction(R.string.copy, Icons.Outlined.ContentCopy) { actions.carry(copy = true) },
            RowAction(R.string.delete, Icons.Outlined.DeleteOutline, act = actions::throwAway),
        )
        val extra: @Composable MoreScope.() -> Unit = {
            val files by key(picked) { produceState(false) { value = withContext(Dispatchers.IO) { picked.all { ensureActive(); File(it).isFile } } } }
            if (files && single != null && single.appFile()) item(R.string.install, Icons.Outlined.InstallMobile) { model.openArchive(single) }
            if (files && archives) item(R.string.inside_archives, Icons.Outlined.Search, model::searchInside)
            if (files) item(R.string.share, Icons.Outlined.Share) { model.shareSelected() }
            if (!files || picked.size > ArchiverModel.SHARED) item(R.string.compress_share, Icons.Outlined.Share) { model.compressSelected(share = true) }
            if (single != null) item(R.string.rename, Icons.Outlined.DriveFileRenameOutline) { keys.naming = single.path }
            else item(R.string.rename, Icons.Outlined.DriveFileRenameOutline) { model.tools.rename((actions.search?.found ?: model.files).filter { it.path in picked }) }
            if (single != null) item(R.string.properties, Icons.Outlined.Info) { actions.properties = single }
            if (single != null && files && !Storage.isArchive(single.name)) item(R.string.open_as_archive, Icons.Outlined.FolderZip) { model.openArchive(single) }
            item(R.string.erase, Icons.Outlined.DeleteForever) { erasing = true }
        }
        val all = primary + listOfNotNull(compress, extract.takeIf { archives })
        Row(Modifier.fillMaxWidth().padding(bottom = if (compact) 0.dp else 4.dp), Arrangement.SpaceBetween) {
            for (action in if (compact) all else primary) Act(action)
            More(extra)
        }
        RowMenu(all, extra)
    }
    if (!compact && archives) Buttons(
        { OutlinedButton(compress.act, it) { Text(stringResource(R.string.compress, picked.size)) } },
        { Button(extract.act, it) { Text(stringResource(R.string.extract_selected, picked.size)) } },
    ) else if (!compact) Button(compress.act, Modifier.fillMaxWidth()) { Text(stringResource(R.string.compress, picked.size)) }
    if (erasing) Sure(single?.let { stringResource(R.string.erase_one, it.name) } ?: stringResource(R.string.erase_sure, picked.size), R.string.erase, { erasing = false }, actions::eraseSelected)
}

internal class RowAction(@StringRes val label: Int, val icon: ImageVector, val enabled: Boolean = true, val act: () -> Unit)

@Composable
internal fun RowMenu(actions: List<RowAction>, extra: @Composable MoreScope.() -> Unit = {}) {
    val keys = LocalKeys.current
    val point = keys.menu ?: return
    val close = { keys.menu = null }
    DisposableEffect(point) { onDispose { close() } }
    // The bottom bar can change height when the right click picks a row.
    var origin by remember { mutableStateOf<IntOffset?>(null) }
    Box(Modifier.onGloballyPositioned { origin = it.positionInRoot().round() }) {
        origin?.let { at -> Box(Modifier.absoluteOffset { point - at }) {
            DropdownMenu(true, close) {
                for (action in actions) DropdownMenuItem({ Text(stringResource(action.label)) }, { close(); action.act() },
                    enabled = action.enabled, leadingIcon = { Icon(action.icon, null) })
                MoreScope(close).extra()
            }
        } }
    }
}

/** A picture with a word under it: a bin is plain to all, an arrow over a folder is not. */
@Composable
internal fun RowScope.Act(action: RowAction) = Column(
    Modifier.weight(1f).clip(RoundedCornerShape(8.dp)).clickable(role = Role.Button, onClick = action.act).heightIn(min = 48.dp).padding(4.dp), Arrangement.Center, Alignment.CenterHorizontally,
) {
    Icon(action.icon, null)
    Text(stringResource(action.label), style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.Center)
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
    val keys = LocalKeys.current
    keys.naming?.let { path ->
        val close = { keys.naming = null }
        if (path.isEmpty()) NameDialog(R.string.new_folder, "", close, actions::newFolder)
        else NameDialog(R.string.rename, File(path).name, close) { actions.rename(File(path), it) }
    }
    actions.conflicts?.let { ask ->
        AlertDialog(
            onDismissRequest = { ask.answer(null) },
            title = { Text(stringResource(R.string.used_names)) },
            text = { Text(model.listed(ask.names)) },
            confirmButton = { TextButton({ ask.answer(true) }) { Text(stringResource(R.string.keep_both)) } },
            dismissButton = { TextButton({ ask.answer(null) }) { Text(stringResource(R.string.cancel)) } },
        )
    }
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
                        if (known == null) SlowRead(file)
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
    val sizes = remember(thrown) { mutableStateMapOf<File, Long>() }
    LaunchedEffect(thrown) { thrown.forEach { sizes[it.item] = actions.brief(it.item).size } }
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
            if (actions.readingTrash) SlowRead(actions)
            else if (thrown.isEmpty()) Nothing(stringResource(R.string.trash_empty, Trash.DAYS), Modifier)
            else {
                if (sizes.size == thrown.size) Text(stringResource(R.string.trash_holds, size(context, sizes.values.sum()), Trash.DAYS), Modifier.padding(16.dp, 8.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                LazyColumn(Modifier.fillMaxSize()) {
                    items(thrown, key = { it.item.path }) { one ->
                        val toggle = { picked = if (one.item in picked) picked - one.item else picked + one.item }
                        FileRow(
                            one.item.name, one.directory, stringResource(R.string.trash_from, place(one.storage.resolve(one.from).parentFile!!), one.daysLeft(now)), size = sizes[one.item]?.let { size(context, it) }.orEmpty(),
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
