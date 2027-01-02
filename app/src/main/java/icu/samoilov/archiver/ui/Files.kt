@file:OptIn(ExperimentalMaterial3Api::class)

package icu.samoilov.archiver.ui

import android.graphics.Bitmap
import android.media.ThumbnailUtils
import android.os.CancellationSignal
import android.util.LruCache
import android.util.Size
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.TextAutoSize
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import icu.samoilov.archiver.Addons
import icu.samoilov.archiver.ArchiverModel
import icu.samoilov.archiver.read.reads
import icu.samoilov.archiver.Disk
import icu.samoilov.archiver.FileActions
import icu.samoilov.archiver.FileInfo
import icu.samoilov.archiver.Filter
import icu.samoilov.archiver.Layout
import icu.samoilov.archiver.FolderPage
import icu.samoilov.archiver.Panel
import icu.samoilov.archiver.Preview
import icu.samoilov.archiver.R
import icu.samoilov.archiver.Storage
import icu.samoilov.archiver.Texts
import icu.samoilov.archiver.Tools
import icu.samoilov.archiver.Trash
import icu.samoilov.archiver.install.appFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val seconds = DateTimeFormatter.ofPattern("dd.MM.yy HH:mm:ss")
private fun toSeconds(time: Long): String = seconds.format(Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()))

@Composable
internal fun FilesTop(model: ArchiverModel, extra: (@Composable MoreScope.() -> Unit)?, menu: @Composable MoreScope.() -> Unit, switch: @Composable () -> Unit, frame: Frame) {
    val folder = model.folder ?: return
    val actions = model.actions
    val search = actions.search
    val files = if (search == null) model.files else search.found.orEmpty()
    val carried = actions.carried
    val keys = LocalKeys.current
    val find = @Composable {
        Tool(if (search == null) Icons.Outlined.Search else Icons.Outlined.SearchOff, stringResource(if (search == null) R.string.find else R.string.stop_finding)) {
            if (search == null) actions.startSearch() else actions.endSearch()
        }
    }
    if (model.active.picking) PickedBar(model, remember(files) { files.map { it.path } }, extra = {
        if (!model.choosing) DocumentActions(model)
        menu()
    }) {
        switch()
        val single = model.selected.singleOrNull()
        if (search != null && single != null && !model.choosing) Tool(Icons.Outlined.FolderOpen, stringResource(R.string.show_in_folder)) { model.reveal(File(single)) }
        if (model.choosing) {
            find()
            OrderButton(model.folders.order, model.folders::sortBy)
        }
    }
    else frame(if (model.choosing) model.tools.recipe?.takeIf { model.adding == null }?.name ?: stringResource(if (model.adding != null) R.string.choose_add else R.string.choose_files) else model.folders.title(folder), above(model, folder)) {
        switch()
        find()
        OrderButton(model.folders.order, model.folders::sortBy)
        if (extra == null) ViewButton(model)
        More {
            menu()
            if (!model.choosing) {
                if (carried == null) item(R.string.select_files, Icons.Outlined.CheckBoxOutlineBlank) { model.active.selecting = true }
                if (search == null) ScanAction(model)
                item(R.string.new_folder, Icons.Outlined.CreateNewFolder) { keys.naming = "" }
                item(R.string.new_file, Icons.Outlined.NoteAdd) { keys.naming = ".txt" }
                if (search == null && actions.pastes()) item(R.string.paste_file, Icons.Outlined.ContentPaste, act = actions::pasteFile)
                Pin(model, folder)
                if (model.tray.files.isNotEmpty()) item(stringResource(R.string.tray_count, model.tray.files.size), Icons.Outlined.Inbox, null, model.tray::show)
                if (search == null && carried == null) item(R.string.toolbox, Icons.Outlined.HomeRepairService) { model.tools.toolbox(folder) }
                if (carried == null) item(R.string.trash, Icons.Outlined.DeleteOutline) { actions.openTrash() }
            }
            DropdownMenuItem({ Text(stringResource(R.string.show_hidden)) }, { model.folders.showHidden(!model.folders.hidden) },
                trailingIcon = { Switch(model.folders.hidden, null) })
            extra?.invoke(this)
        }
    }
}

@Composable
private fun MoreScope.Pin(model: ArchiverModel, folder: File) {
    item(if (folder in model.folders.pins) R.string.unpin else R.string.pin, Icons.Outlined.PushPin) { model.folders.pin(folder) }
}

private fun above(model: ArchiverModel, folder: File) =
    generateSequence(model.folders.up(folder), model.folders::up).toList().asReversed().map { up -> Step(model.folders.title(up), beside(model, up)) { model.browse(up, model.choosing) } }

private fun beside(model: ArchiverModel, folder: File) =
    if (model.folders.up(folder) == null) null else Beside(folder, model.folders.hidden, { model.actions.copyPaths(listOf(it)) }) { model.browse(it, model.choosing) }

@Composable
internal fun FilesBottom(model: ArchiverModel, wide: Boolean) {
    val actions = model.actions
    val carried = actions.carried
    when {
        model.adding != null -> Bottom {
            Buttons(
                { OutlinedButton(model.making::cancelAdding, it) { Text(stringResource(R.string.cancel)) } },
                { Button(model.making::addSelected, it, enabled = model.selected.isNotEmpty()) { Text(stringResource(R.string.add_files)) } },
            )
        }
        carried != null && !model.choosing -> CarryBar(actions, carried, model.folder ?: return)
        model.selected.isNotEmpty() -> PickedActions(model, wide)
        actions.canUndo -> Bottom { Undo(actions) }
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
    val detailed = model.folders.detailed
    val carried = actions.carried
    val search = panel.search
    val grid = search == null && model.folders.views.at(folder) == Layout.Grid
    val picking = panel.choosing || panel.picking
    val top = folder == model.root && search == null && (panel.choosing || !panel.picking)
    val cards = if (top) model.folders.cards else emptyList()
    val read = if (search == null) page.files else search.found
    val files = read.orEmpty()
    val info = search?.info ?: page.info
    if (crumbs && (panel.picking || search == null && folder != model.root))
        Crumbs(above(model, folder), current = model.folders.title(folder), here = beside(model, folder))
    if (search != null) Search(model, panel, folder, search)
    ListTools {
        if (carried != null && panel === model.active && search == null) {
            val places by key(actions.places, folder) { produceState(emptyList<File>()) {
                value = withContext(Dispatchers.IO) { actions.places.filter { ensureActive(); it != folder && it.isDirectory } }
            } }
            Places(places, model)
        }
        if (top) QuickFolders(model) { model.activate(panel); model.browse(it, model.choosing) }
        if (detailed && !grid && search == null && page.free != null) {
            val count = files.size - page.folders
            val here = pluralStringResource(R.plurals.files, count, count)
            Summary(stringResource(R.string.folder_summary, pluralStringResource(R.plurals.folders, page.folders, page.folders), here, size(context, page.bytes), size(context, page.free ?: 0)))
        }
        if (panel.choosing && panel.selected.isNotEmpty()) {
            val elsewhere = remember(panel.selected, info) { panel.selected.count { File(it) !in info } }
            if (search != null || elsewhere > 0) Summary(stringResource(R.string.elsewhere, panel.selected.size, elsewhere))
        }
    }
    if (search?.running == true || search == null && read == null) SlowRead(search?.text ?: folder)
    if (read.isNullOrEmpty() && cards.isEmpty()) SideEffect { drag.state = null }
    when {
        read == null -> Unit
        files.isEmpty() && cards.isEmpty() -> if (search?.running != true) Nothing(stringResource(if (search == null) R.string.empty else R.string.not_found), Modifier)
        else -> key(folder, search?.text, search?.chips, grid) {
            val state = when {
                grid -> panel.grids.getOrPut(folder.path, ::LazyGridState)
                search != null -> panel.list("search")
                else -> panel.list(folder.path)
            }
            val paths = remember(files) { paths(files.size) { files[it].path } }
            val list = keyList(model, panel, if (search == null) folder.path else panel.listKey, state, paths, { cards.size + it }) {
                model.openFile(files[it])
            }
            val area = with(drag) { Modifier.fillMaxSize().track(state) }
            Runner(state, Modifier.fillMaxSize(), { files.getOrNull(it - cards.size)?.name }) { if (state is LazyGridState) LazyVerticalGrid(GridCells.Adaptive(110.dp), area, state,
                horizontalArrangement = Arrangement.spacedBy(3.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                items(cards, key = { it.folder.path }, contentType = { "card" }) { card ->
                    Cell(Modifier.dropHighlight(drag.target == card.folder), card.name, folder = true, card = true) {
                        model.activate(panel); model.browse(card.folder, model.choosing)
                    }
                }
                items(files, key = { it.path }, contentType = { if (info.getValue(it).folder) "folder" else "file" }) { file ->
                    Box(Modifier.animateItem(null, fadeOutSpec = null).dropHighlight(drag.target == file)) {
                        OneFile(model, panel, file, info.getValue(file), null, list, picking, carried != null)
                    }
                }
            } else LazyColumn(area, state as LazyListState) {
                items(cards, key = { it.folder.path }, contentType = { "card" }) { card ->
                    Box(Modifier.dropHighlight(drag.target == card.folder)) {
                        FileRow(card.name, true, stringResource(R.string.free, size(context, card.free)), detailed = detailed, card = true) { model.activate(panel); model.browse(card.folder, model.choosing) }
                    }
                }
                items(files, key = { it.path }, contentType = { "file" }) { file ->
                    // Out of the folder it lies in, a name says too little.
                    val where = if (search == null) null else file.parentFile!!.toRelativeString(folder).ifEmpty { null }
                    Box(Modifier.animateItem(null, fadeOutSpec = null).dropHighlight(drag.target == file)) {
                        OneFile(model, panel, file, info.getValue(file), where, list, picking, carried != null)
                    }
                }
            } }
        }
    }
}

@Composable
private fun Search(model: ArchiverModel, panel: Panel, folder: File, search: FileActions.Search) {
    val actions = model.actions
    val chips = search.chips
    val empty = search.text.isBlank()
    val count = search.found?.size
    val focus = LocalFocusManager.current
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val compact = maxHeight < 370.dp || largeText()
        val room = if (empty && chips.isEmpty()) (maxHeight - 52.dp).coerceAtLeast(64.dp) else (maxHeight * 0.68f).coerceAtLeast(64.dp)
        Column(Modifier.fillMaxWidth().heightIn(max = room).verticalScroll(rememberScrollState())) {
            SearchField(search.text, panel.picking, panel === model.active, { model.activate(panel) }) {
                model.activate(panel); actions.find(panel, it)
            }
            if (compact && count != null && !search.running && panel.more == null) Summary(stringResource(R.string.found, count))
            val filters = @Composable {
                for (chip in if (compact) Filter.entries.sortedByDescending { it in chips } else Filter.entries) {
                    val on = chip in chips
                    if (!on && !empty) continue
                    val label = when (chip) {
                        Filter.Photos -> R.string.photos
                        Filter.Documents -> R.string.documents
                        Filter.Archives -> R.string.archive_files
                        Filter.Apk -> R.string.apk_filter
                        Filter.Large -> R.string.large_files
                        Filter.Week -> R.string.last_week
                    }
                    FilterChip(on, {
                        focus.clearFocus()
                        model.activate(panel)
                        actions.find(panel, search.text, if (on) chips - chip else chips + chip)
                    }, { Text(stringResource(label)) }, leadingIcon = if (on) ({ Icon(Icons.Outlined.Check, null, Modifier.size(18.dp)) }) else null)
                }
            }
            val area = Modifier.padding(horizontal = 12.dp)
            if (compact && !empty && chips.isNotEmpty()) Row(area.horizontalScroll(rememberScrollState()), Arrangement.spacedBy(6.dp)) { filters() }
            else if (empty || chips.isNotEmpty()) FlowRow(area, horizontalArrangement = Arrangement.spacedBy(6.dp)) { filters() }
            if (count != null && !search.running) {
                if (!compact && panel.more == null) Summary(stringResource(R.string.found, count))
                if (panel.more != null) Row(Modifier.fillMaxWidth().padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.search_paused, count), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                    TextButton({ model.activate(panel); actions.continueSearch() }, Modifier.weight(1f, false)) { Text(stringResource(R.string.search_more)) }
                }
            }
            else if (!panel.choosing) TextButton({ model.activate(panel); model.tools.seek(folder, text = search.text) }, Modifier.padding(horizontal = 8.dp)) { Text(stringResource(R.string.seek_here)) }
            if (empty) Summary(stringResource(R.string.search_below, model.folders.title(folder)))
        }
    }
}

@Composable
private fun Modifier.dropHighlight(on: Boolean) = if (on) border(3.dp, MaterialTheme.colorScheme.tertiary) else this

/** Just thrown away, moved or renamed, and one tap brings it back. */
@Composable
fun Undo(actions: FileActions) = Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
    val step = actions.step?.takeIf { actions.thrown.isEmpty() }
    Text(when {
        step == null -> stringResource(R.string.in_trash, actions.thrown.size)
        step.renamed -> stringResource(R.string.renamed_to, step.moves.first().to.name)
        else -> stringResource(R.string.moved, step.moves.size)
    }, Modifier.weight(1f), maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
    TextButton(actions::undo) { Text(stringResource(if (step == null) R.string.bring_back else R.string.undo_step)) }
}

@Composable
private fun OneFile(model: ArchiverModel, panel: Panel, file: File, info: FileInfo, where: String?, list: KeyList, picking: Boolean, carrying: Boolean) {
    val context = LocalContext.current
    val detailed = model.folders.detailed
    val keys = LocalKeys.current
    val folder = info.folder
    val modified = info.modified
    val picked = if (picking && !carrying) panel.isPicked(file.path) else null
    val hold: (() -> Unit)? = if (carrying) null else ({ if (list.matches) { model.activate(panel); model.hold(file.path, list.paths) } })
    val click = click@{
        if (!list.matches) return@click
        model.activate(panel)
        if (picking && !carrying && (!keys.mouse || panel.choosing || panel.selecting) && !(model.choosing && folder))
            model.toggle(file.path) else model.openFile(file)
    }
    val row = Modifier.row(list, model, file.path)
    val photo = !folder && Preview.isPicture(file.name)
    val video = !folder && !photo && isVideo(file.name)
    val thumbnail = photo || video
    if (list.state is LazyGridState) {
        Cell(row, file.name, folder, picked = picked, hold = hold, video = video,
            picture = if (thumbnail) ({ Thumbnail(file, modified, list) }) else null, click = click)
        return
    }
    // Folders are added up only while they are in sight. What was known before stays until then.
    val facts by key(info, detailed) { produceState(if (folder) model.actions.weights.last(file) else null) {
        if (folder) { delay(100); value = model.actions.weights.of(file, modified) }
        else if (detailed && Preview.isPicture(file.name)) value = reading.withPermit { model.actions.brief(file) }
    } }
    val weight = facts?.takeIf { folder && (it.whole || it.size > 0) }?.let { (if (it.whole) "" else "≥ ") + if (detailed) exactSize(it.size) else size(context, it.size) }
    val details = if (detailed) listOfNotNull(toSeconds(modified), facts?.dimensions, facts?.takeIf { it.whole }?.files?.let { pluralStringResource(R.plurals.files, it, it) }, where) else listOfNotNull(where, date(context, modified))
    FileRow(
        file.name, folder, details.joinToString(" · "), size = if (folder) weight.orEmpty() else if (detailed) exactSize(info.size) else size(context, info.size),
        modifier = row, detailed = detailed, picked = picked,
        onPick = if (carrying) null else ({ model.activate(panel); model.toggle(file.path) }),
        onHold = hold, picture = if (!detailed && thumbnail) ({ Thumbnail(file, modified, list) }) else null, onClick = click,
    )
}

@Composable
private fun Cell(modifier: Modifier, name: String, folder: Boolean, card: Boolean = false, picked: Boolean? = null,
    hold: (() -> Unit)? = null, video: Boolean = false, picture: (@Composable () -> Unit)? = null, click: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Box(modifier.fillMaxWidth().aspectRatio(1f).background(colors.surfaceContainerLow)
        .combinedClickable(onLongClick = hold, onClick = click).semantics {
            if (picture != null) contentDescription = name
            if (picked != null) selected = picked
        }, Alignment.Center) {
        if (picture == null) Column(Modifier.padding(4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Tile(name, folder, false, small = largeText(), card)
            Text(name, Modifier.padding(top = 4.dp), maxLines = 2, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
        } else picture()
        if (video) Icon(Icons.Outlined.PlayArrow, stringResource(R.string.video),
            Modifier.align(Alignment.BottomStart).padding(5.dp).size(20.dp).background(colors.scrim.copy(alpha = 0.65f), RoundedCornerShape(50)),
            androidx.compose.ui.graphics.Color.White)
        if (picked != null) {
            if (picked) Box(Modifier.matchParentSize().border(3.dp, colors.primary))
            Icon(if (picked) Icons.Outlined.Check else Icons.Outlined.CheckBoxOutlineBlank, null, Modifier.align(Alignment.TopEnd).padding(5.dp).size(24.dp)
                .background(colors.primary, RoundedCornerShape(50)).padding(2.dp), colors.onPrimary)
        }
    }
}

private val reading = Semaphore(2)
private val thumbnails = object : LruCache<String, Bitmap>(minOf(Runtime.getRuntime().maxMemory() / 8, 48L shl 20).toInt()) {
    override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
}
private fun isVideo(name: String) = Storage.mime(name).startsWith("video/")

@Composable
internal fun Thumbnail(file: File, modified: Long, list: KeyList? = null, large: Boolean = false) {
    val grid = large || list?.state is LazyGridState
    val side = if (grid) 384 else 128
    val id = "${file.path}/$modified/$side"
    // Lazy layouts also compose cells just outside the viewport.
    val visible by remember(list, file) { derivedStateOf { list == null || file.path in list.visible } }
    val picture by key(id) { produceState(thumbnails[id], visible) {
        if (visible && value == null) value = reading.withPermit {
            thumbnails[id] ?: withContext(Dispatchers.IO) {
                suspendCancellableCoroutine<Bitmap?> { wait ->
                    val signal = CancellationSignal()
                    wait.invokeOnCancellation { signal.cancel() }
                    val size = Size(side, side)
                    val bitmap = try {
                        if (isVideo(file.name)) ThumbnailUtils.createVideoThumbnail(file, size, signal)
                        else ThumbnailUtils.createImageThumbnail(file, size, signal)
                    } catch (_: Exception) { null } catch (_: OutOfMemoryError) { null }
                    if (wait.isActive && bitmap != null) thumbnails.put(id, bitmap)
                    wait.resume(bitmap)
                }
            }
        }
    } }
    val area = if (grid) Modifier.fillMaxSize() else Modifier.size(40.dp).clip(RoundedCornerShape(8.dp))
    picture?.let { Image(it.asImageBitmap(), null, area, contentScale = ContentScale.Crop) } ?: Tile(file.name, false, false, small = false, card = false)
}

/** A menu behind three dots. */
/** @param page a screen of its own, with room to say what each thing does */
class MoreScope(private val page: Boolean = false, private val close: () -> Unit) {
    @Composable
    fun item(@StringRes label: Int, icon: ImageVector, act: () -> Unit) = item(stringResource(label), icon, null as String?, act)

    @Composable
    fun item(@StringRes label: Int, icon: ImageVector, @StringRes about: Int, act: () -> Unit) = item(stringResource(label), icon, stringResource(about), act)

    @Composable
    fun item(label: String, icon: ImageVector, about: String?, act: () -> Unit) {
        if (page) ListItem({ Text(label) }, Modifier.clickable(role = Role.Button) { close(); act() }, supportingContent = about?.let { { Text(it) } }, leadingContent = { Icon(icon, null) })
        else DropdownMenuItem({ Text(label) }, { close(); act() }, leadingIcon = { Icon(icon, null) })
    }

    @Composable
    fun Erase(act: () -> Unit) {
        val red = MaterialTheme.colorScheme.error
        HorizontalDivider()
        DropdownMenuItem({ Text(stringResource(R.string.erase), color = red) }, { close(); act() },
            leadingIcon = { Icon(Icons.Outlined.DeleteForever, null, tint = red) })
    }
}
@Composable
fun More(items: @Composable MoreScope.() -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        Tool(Icons.Outlined.MoreVert, stringResource(R.string.more_actions)) { open = true }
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
    }, placeholder = { Text(stringResource(R.string.find_hint), maxLines = 1, overflow = TextOverflow.Ellipsis) }, singleLine = true,
        trailingIcon = if (text.isEmpty()) null else ({ Tool(Icons.Outlined.Clear, stringResource(R.string.clear_search)) { change("") } }),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = { focused.clearFocus() }))
}

/** Where files went before, one tap away. */
@Composable
private fun Places(places: List<File>, model: ArchiverModel) {
    if (places.isEmpty()) return
    Text(stringResource(R.string.recent_folders), Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp), Arrangement.spacedBy(8.dp)) {
        places.forEach { AssistChip({ model.browse(it) }, { Text(model.folders.title(it), maxLines = 1) }) }
    }
}

@Composable
private fun CarryBar(actions: FileActions, carried: FileActions.Carried, folder: File) = Bottom {
    val from = carried.from
    val enabled = carried.canPut(folder)
    val label = when {
        !carried.copy -> R.string.move_here
        folder == from -> R.string.duplicate_here
        else -> R.string.copy_here
    }
    Text(carried.files.singleOrNull()?.name ?: stringResource(R.string.picked, carried.files.size), maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
    if (from != null) Text(if (enabled) stringResource(R.string.from, place(from)) else stringResource(R.string.choose_another), Modifier.padding(bottom = 4.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.StartEllipsis)
    Buttons(
        { OutlinedButton(actions::dropCarried, it) { Text(stringResource(R.string.cancel)) } },
        { Button(actions::put, it, enabled = enabled) { Text(stringResource(label)) } },
    )
}

private val logs = setOf("log", "txt", "out", "err", "trace")

/** What is wanted now and then. In a menu it would stand between people and what they do every day. */
@Composable
internal fun ToolboxScreen(model: ArchiverModel, tool: Tools.Toolbox, snackbar: @Composable () -> Unit) {
    val picked = model.selected
    val folder = tool.folder
    val context = LocalContext.current
    val safe by key(tool) { produceState(false) { value = withContext(Dispatchers.IO) { Addons.engine(context) != null } } }
    Scaffold(topBar = { Bar(stringResource(R.string.toolbox), model.tools::back) }, snackbarHost = snackbar) { padding ->
        Column(Modifier.padding(padding).fillMaxSize().verticalScroll(rememberScrollState())) {
            with(MoreScope(page = true, close = model.tools::close)) {
                if (folder != null) {
                    Summary(model.folders.title(folder))
                    if (model.link.there && folder != model.root) item(R.string.link_send_tool, Icons.Outlined.Devices, R.string.link_tool) { model.link.show(listOf(folder)) }
                    item(R.string.seek, Icons.Outlined.FindInPage, R.string.seek_tool) { model.tools.seek(folder) }
                    item(R.string.room, Icons.Outlined.DataUsage, R.string.room_tool) { model.tools.room(folder) }
                    item(R.string.tidy, Icons.Outlined.CleaningServices, R.string.tidy_tool) { model.tools.tidy(folder) }
                    item(R.string.twins_find, Icons.Outlined.FileCopy, R.string.twins_tool) { model.tools.twins(folder) }
                    item(R.string.play_folder, Icons.Outlined.Headphones, R.string.play_tool) { model.showing.playFolder(folder) }
                    if (safe) item(R.string.safe_shoot, Icons.Outlined.PhotoCamera, R.string.safe_shoot_tool) { model.safes.ask(listOf(folder), snapshot = true) }
                } else if (picked.isNotEmpty()) {
                    val files = picked.map(::File)
                    val single = files.singleOrNull()
                    Summary(single?.name ?: pluralStringResource(R.plurals.files, files.size, files.size))
                    if (model.link.there) item(R.string.link_send_tool, Icons.Outlined.Devices, R.string.link_tool) { model.link.show(files) }
                    DocumentActions(model)
                    if (single != null) item(R.string.xray, Icons.Outlined.Troubleshoot, R.string.xray_tool) { model.tools.look(single) }
                    item(R.string.seek, Icons.Outlined.FindInPage, R.string.seek_tool) { model.tools.seek(null, files) }
                    if (picked.all(Storage::isArchive)) item(R.string.inside_archives, Icons.Outlined.Search, R.string.inside_tool, model::searchInside)
                    item(R.string.mend_protect, Icons.Outlined.HealthAndSafety, R.string.mend_tool) { model.rescue.askProtect(files) }
                    if (single != null) item(R.string.carve, Icons.Outlined.Construction, R.string.carve_tool) { model.rescue.carve(single) }
                    item(R.string.make_sums, Icons.Outlined.Tag, R.string.sums_tool, model.checking::makeSums)
                    if (single != null && (!Storage.isArchive(single.name) || reads(single.name))) item(R.string.open_as_archive, Icons.Outlined.FolderZip, R.string.as_archive_tool) { model.openArchive(single) }
                    if (picked.size == 2 && picked.all(Texts::has)) item(R.string.diff, Icons.Outlined.Difference, R.string.diff_tool) { model.tools.diff(files) }
                    if (picked.size <= 2 && picked.all { it.substringAfterLast('.').lowercase() in logs }) item(if (single != null) R.string.log else R.string.log_compare, Icons.Outlined.Description, R.string.log_tool) { model.tools.log(files) }
                    if (safe) item(R.string.safe_add, Icons.Outlined.Lock, R.string.safe_tool) { model.safes.ask(files, snapshot = false) }
                }
            }
        }
    }
}

@Composable
private fun PickedActions(model: ArchiverModel, wide: Boolean) = Bottom {
    val actions = model.actions
    val picked = model.selected
    val single = picked.singleOrNull()?.let(::File)
    val keys = LocalKeys.current
    var erasing by remember { mutableStateOf(false) }
    val compact = wide && !largeText()
    val compress = RowAction(R.string.compress_now, Icons.Outlined.FolderZip) { model.making.compressSelected() }
    val recipe = model.tools.recipe?.takeIf { model.choosing }
    val extract = RowAction(R.string.extract_all, Icons.Outlined.Unarchive, act = model.extracting::extractSelected)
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
            if (files) item(R.string.share, Icons.Outlined.Share) { model.showing.shareSelected() }
            if (files) {
                item(R.string.parcel_menu, Icons.Outlined.Inventory2) { model.tools.parcel(picked.map(::File)) }
                for (recipe in model.tools.recipes.take(3)) item(recipe.name, Icons.Outlined.Bookmark, null as String?) { model.tools.parcel(picked.map(::File), recipe) }
            }
            if (!files || picked.size > ArchiverModel.SHARED) item(R.string.compress_share, Icons.Outlined.Share) { model.making.compressSelected(share = true) }
            if (single != null && (actions.search?.info ?: model.page.info)[single]?.folder == true) Pin(model, single)
            if (single != null) item(R.string.rename, Icons.Outlined.DriveFileRenameOutline) { keys.naming = single.path }
            else item(R.string.rename, Icons.Outlined.DriveFileRenameOutline) { model.tools.rename((actions.search?.found ?: model.files).filter { it.path in picked }) }
            item(R.string.tray_add, Icons.Outlined.Inbox) { model.tray.add(picked.map(::File)) }
            item(R.string.copy_path, Icons.Outlined.ContentCopy) { actions.copyPaths(picked.map(::File)) }
            if (single != null) item(R.string.properties, Icons.Outlined.Info) { actions.properties = single }
            if (files) item(R.string.toolbox, Icons.Outlined.HomeRepairService) { model.tools.toolbox(null) }
            Erase { erasing = true }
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
    ) else if (recipe != null) Button({ model.tools.parcel(picked.map(::File), recipe) }, Modifier.fillMaxWidth()) { Text(recipe.name + " · " + picked.size) }
    else if (!compact) Button(compress.act, Modifier.fillMaxWidth()) { Text(stringResource(R.string.compress, picked.size)) }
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
                MoreScope(close = close).extra()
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
    // A word is not to be broken in two when the text is large.
    Text(stringResource(action.label), style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.Center, maxLines = 1,
        autoSize = TextAutoSize.StepBased(7.sp, MaterialTheme.typography.labelMedium.fontSize, .5.sp))
}

@Composable
internal fun Sure(title: String, @StringRes action: Int, close: () -> Unit, act: () -> Unit) = AlertDialog(
    onDismissRequest = close,
    text = {
        Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(16.dp)) {
            Text(title, style = MaterialTheme.typography.headlineSmall)
            Text(stringResource(R.string.for_good))
        }
    },
    confirmButton = { TextButton({ close(); act() }) { Text(stringResource(action), color = MaterialTheme.colorScheme.error) } },
    dismissButton = { TextButton(close) { Text(stringResource(R.string.cancel)) } },
)

/** @param done says what is wrong with the name, or null when all is well */
@Composable
internal fun NameDialog(@StringRes title: Int, name: String, close: () -> Unit, done: (String) -> String?) {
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
        if (path.isEmpty()) NameDialog(R.string.new_folder, "", close) { actions.make(it, true) }
        else if (path == ".txt") NameDialog(R.string.new_file, stringResource(R.string.file_suggestion), close) { actions.make(it, false) }
        else NameDialog(R.string.rename, File(path).name, close) { actions.rename(File(path), it) }
    }
    actions.conflicts?.let { ask ->
        AlertDialog(
            onDismissRequest = { ask.answer(null) },
            title = { Text(stringResource(R.string.used_names)) },
            text = { Text(model.extracting.listed(ask.names)) },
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
    val info by produceState<FileInfo?>(null, file) { value = withContext(Dispatchers.IO) { FileInfo.read(file) } }
    val facts by produceState<FileActions.Facts?>(null, file) { value = withContext(Dispatchers.IO) { model.actions.facts(file) } }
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
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f)) { Fact(R.string.path, file.path) }
                        Tool(Icons.Outlined.ContentCopy, stringResource(R.string.copy_path)) { model.actions.copy(file.path) }
                    }
                    val context = LocalContext.current
                    facts.let { known ->
                        if (known == null) SlowRead(file)
                        else {
                            val bytes = exactSize(known.size)
                            val short = size(context, known.size)
                            Fact(R.string.size, if (short == bytes) bytes else stringResource(R.string.bytes, short, bytes))
                            if (known.title.isNotBlank()) Fact(R.string.read_title, known.title)
                            if (known.author.isNotBlank()) Fact(R.string.read_author, known.author)
                            known.files?.let { Fact(R.string.inside, pluralStringResource(R.plurals.files, it, it)) }
                            known.packed?.let { Fact(R.string.inside, pluralStringResource(R.plurals.files, it, it)) }
                            known.dimensions?.let { Fact(R.string.dimensions, it) }
                            known.encoding?.let { Fact(R.string.encoding, it) }
                            if (known.locked) Text(stringResource(R.string.locked))
                        }
                    }
                    info?.let { Fact(R.string.modified, toSeconds(it.modified)) }
                    if (info?.folder == false) {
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
    var picked by remember(thrown) { mutableStateOf(emptySet<File>()) }
    var emptying by remember(thrown) { mutableStateOf(false) }
    var erasing by remember(thrown) { mutableStateOf(false) }
    val chosen = thrown.filter { it.item in picked }
    val now = remember { System.currentTimeMillis() }
    // How much room it takes is the first thing people ask of a trash.
    val sizes = remember(thrown) { mutableStateMapOf<File, Long>() }
    LaunchedEffect(thrown) { thrown.forEach { sizes[it.item] = actions.brief(it.item).size } }
    Scaffold(
        topBar = {
            Bar(stringResource(R.string.trash), { model.back() }) {
                if (thrown.isNotEmpty()) More {
                    item(R.string.empty_trash, Icons.Outlined.DeleteSweep) { emptying = true }
                    if (chosen.isNotEmpty()) Erase { erasing = true }
                }
            }
        },
        bottomBar = {
            if (thrown.isNotEmpty()) Bottom {
                Button({ actions.bringBack(chosen); picked = emptySet() }, Modifier.fillMaxWidth(), enabled = chosen.isNotEmpty()) {
                    Text(if (chosen.isEmpty()) stringResource(R.string.bring_back) else stringResource(R.string.restore_selected, chosen.size))
                }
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
                            detailed = model.folders.detailed, picked = one.item in picked, onPick = toggle, onClick = toggle,
                        )
                    }
                }
            }
        }
    }
    if (emptying) Sure(stringResource(R.string.empty_sure), R.string.empty_trash, { emptying = false }) {
        actions.erase(thrown); picked = emptySet()
    }
    if (erasing) Sure(
        chosen.singleOrNull()?.let { stringResource(R.string.erase_one, it.item.name) } ?: stringResource(R.string.erase_sure, chosen.size),
        R.string.erase, { erasing = false },
    ) { actions.erase(chosen); picked = emptySet() }
}
