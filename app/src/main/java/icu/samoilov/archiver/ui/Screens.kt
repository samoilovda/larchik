@file:OptIn(ExperimentalMaterial3Api::class)

package icu.samoilov.archiver.ui

import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import icu.samoilov.archiver.Revision
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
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
import icu.samoilov.archiver.Extracting
import icu.samoilov.archiver.Inside
import icu.samoilov.archiver.Panel
import icu.samoilov.archiver.R
import icu.samoilov.archiver.Shelf
import icu.samoilov.archiver.Storage
import icu.samoilov.archiver.Trash
import icu.samoilov.archiver.engine.Entry
import icu.samoilov.archiver.engine.Listing
import icu.samoilov.archiver.engine.NameEncoding
import icu.samoilov.archiver.install.appFile
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** How many files the result shows. */
private const val FIRST = 5

/** Archives first: people come here with one they have just been sent. */
@Composable
internal fun HomeScreen(model: ArchiverModel, snackbar: @Composable () -> Unit, wide: Boolean) = Scaffold(
    topBar = { RecentTop(model, wide, false) },
    bottomBar = { RecentBottom(model, wide, false) },
    snackbarHost = snackbar,
) { padding -> RecentList(model, model.active, Modifier.padding(padding)) }

@Composable
internal fun RecentTop(model: ArchiverModel, wide: Boolean, both: Boolean) {
    if (model.selected.isNotEmpty()) PickedBar(model, model.folders.recent.orEmpty().map { it.file.path }, extra = {
        model.selected.singleOrNull()?.let(::File)?.takeIf { it.appFile() }?.let { file ->
            item(R.string.install, Icons.Outlined.InstallMobile) { model.openArchive(file) }
        }
    }) {
        if (wide) PanelButton(model)
        Tool(Icons.Outlined.Search, stringResource(R.string.inside_archives), act = model::searchInside)
    } else {
        val tools: @Composable RowScope.() -> Unit = {
            Tool(Icons.Outlined.MusicNote, stringResource(R.string.all_music)) { model.showing.playMusic() }
            if (model.link.there) Tool(Icons.Outlined.Devices, stringResource(R.string.link_devices)) { model.link.show(emptyList()) }
            ViewButton(model)
            if (wide) PanelButton(model)
            Tool(Icons.Outlined.Info, stringResource(R.string.about)) { model.about = true }
        }
        if (both) Heads(model, tools = tools) else Bar(stringResource(R.string.app_name), null, actions = tools)
    }
}

@Composable
internal fun RecentBottom(model: ArchiverModel, wide: Boolean, both: Boolean) = Bottom {
    val panel = model.active
    val picked = panel.selected
    if (picked.isEmpty()) {
        if (model.actions.thrown.isNotEmpty()) Undo(model.actions)
        Buttons(
            { OutlinedButton({ model.browse() }, it) { Text(stringResource(R.string.all_files)) } },
            { Button({ model.browse(choose = true) }, it) { Text(stringResource(R.string.compress_files)) } },
        )
        return@Bottom
    }
    val actions = model.actions
    DisposableEffect(panel, picked) { onDispose { actions.confirmRecent = null } }
    actions.confirmRecent?.let { (share, files) ->
        val action = if (share) R.string.share else R.string.delete
        AlertDialog(
            onDismissRequest = { actions.confirmRecent = null },
            title = { Text(stringResource(action)) },
            text = { Text(pluralStringResource(R.plurals.archives, picked.size, picked.size) + " · " + pluralStringResource(R.plurals.files, files.size, files.size)) },
            confirmButton = { TextButton({ actions.recent(share, files) }) { Text(stringResource(action)) } },
            dismissButton = { TextButton({ actions.confirmRecent = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    val compact = wide && !largeText()
    val primary = listOfNotNull(
        RowAction(R.string.share, Icons.Outlined.Share) { actions.checkRecent(true) },
        picked.singleOrNull()?.let { path -> RowAction(R.string.show_in_folder, Icons.Outlined.FolderOpen) { model.reveal(File(path), both) } },
        RowAction(R.string.delete, Icons.Outlined.DeleteOutline) { actions.checkRecent(false) },
    )
    val extract = RowAction(R.string.extract_all, Icons.Outlined.Unarchive, act = model.extracting::extractSelected)
    Row(Modifier.fillMaxWidth().padding(bottom = if (compact) 0.dp else 4.dp)) {
        for (action in primary) Act(action)
        if (compact) Act(extract)
    }
    if (!compact) Button(extract.act, Modifier.fillMaxWidth()) { Text(stringResource(R.string.extract_selected, picked.size)) }
    RowMenu(primary + extract)
}

@Composable
internal fun RecentList(model: ArchiverModel, panel: Panel, modifier: Modifier) {
    val context = LocalContext.current
    val recent = model.folders.recent
    val detailed = model.folders.detailed
    when {
        recent == null -> Box(modifier) { SlowRead(model) }
        recent.isEmpty() -> Column(modifier.fillMaxSize()) {
          ShelfRow(model)
          Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp), Arrangement.spacedBy(16.dp, Alignment.CenterVertically), Alignment.CenterHorizontally) {
            if (!LocalCompact.current) Mark()
            Text(stringResource(R.string.no_archives), textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
          }
        }
        else -> {
            val keys = LocalKeys.current
            val state = panel.list("")
            val shelf = Shelf.items.any { it.file !in Shelf.missing }
            val groups = remember(recent) {
                val now = System.currentTimeMillis()
                recent.groupBy { Storage.age(it.added, now) }
            }
            val positions = remember(groups) { Groups(groups.values.map { it.size }) }
            val paths = remember(recent) { recent.map { it.file.path } }
            val list = keyList(model, panel, "", state, paths, { positions.position(it) + 1 + if (shelf) 1 else 0 }) { model.showing.openRecent(recent[it].file) }
            Runner(state, modifier.fillMaxSize()) { LazyColumn(modifier.fillMaxSize(), state) {
                if (shelf) item("shelf", "shelf") { ShelfRow(model) }
                item {
                    Text(stringResource(R.string.recent_archives), Modifier.padding(16.dp, 8.dp).semantics { heading() }, style = MaterialTheme.typography.titleMedium)
                    if (detailed) Summary(stringResource(R.string.sum_archives, recent.size) + " · " + size(context, recent.sumOf { it.size }))
                }
                for ((age, found) in groups) {
                    item(age, "age") { Text(stringResource(when (age) { Storage.Age.Today -> R.string.today; Storage.Age.Week -> R.string.this_week; Storage.Age.Earlier -> R.string.earlier }), Modifier.padding(16.dp, 8.dp).semantics { heading() }, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary) }
                    items(found, key = { it.file.path }, contentType = { 0 }) { item ->
                        val (file, added) = item
                        val from = if (detailed) exactDate(added) + " · " + place(file.parentFile!!) else file.parentFile?.name.orEmpty() + " · " + date(context, added)
                        FileRow(file.name, false, from, size = if (detailed) exactSize(item.size) else size(context, item.size), detailed = detailed,
                            modifier = Modifier.row(list, model, file.path), picked = if (panel.selected.isNotEmpty()) file.path in panel.selected else null,
                            onPick = { model.activate(panel); model.toggle(file.path) },
                            onHold = { model.activate(panel); model.hold(file.path, paths) },
                        ) { model.activate(panel); if (panel.selected.isNotEmpty() && !keys.mouse) model.toggle(file.path) else model.showing.openRecent(file) }
                    }
                }
                if (recent.size == Storage.RECENT) item { Summary(stringResource(R.string.recent_limit, Storage.RECENT)) }
            } }
        }
    }
}

@Composable
internal fun InsideScreen(model: ArchiverModel, search: Inside, snackbar: @Composable () -> Unit) = Scaffold(
    topBar = { Bar(stringResource(R.string.inside_archives), { model.back() }) {
        if (search.reading != null) TextButton(search::stop) { Text(stringResource(R.string.stop_search)) }
    } },
    snackbarHost = snackbar,
) { padding ->
    val state = model.list("inside")
    Column(Modifier.padding(padding).fillMaxSize()) {
        SearchField(search.text, false) { state.requestScrollToItem(0); search.find(it) }
        search.reading?.let { file ->
            SlowRead(search.text) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Summary(file.name)
            }
        }
        if (search.stopped) Summary(stringResource(R.string.search_stopped))
        val groups = search.groups
        if (groups.isEmpty() && search.text.isNotBlank() && search.reading == null && !search.stopped) Nothing(stringResource(R.string.not_found), Modifier)
        val hits = remember(groups) { groups.filter { it.paths.isNotEmpty() } }
        val positions = remember(hits) { Groups(hits.map { it.paths.size }) }
        val paths = remember(hits) { paths(positions.size) {
            val group = hits[positions.group(it)]
            "${group.file}\u0000${group.paths[positions.offset(it)]}"
        } }
        val list = keyList(model, model.active, model.active.listKey, state, paths, positions::position) {
            val group = hits[positions.group(it)]
            model.openHit(group, group.paths[positions.offset(it)])
        }
        LazyColumn(Modifier.fillMaxSize(), state) {
            for (group in groups) if (group.problem == null) {
                item { Summary(group.file.name + " · " + stringResource(R.string.found, group.paths.size)) }
                items(group.paths, key = { "${group.file}\u0000$it" }, contentType = { 0 }) { path ->
                    FileRow(path.substringAfterLast('/'), false, path.substringBeforeLast('/', ""), modifier = Modifier.row(list, model, "${group.file}\u0000$path")) { model.openHit(group, path) }
                }
            }
            if (groups.any { it.problem != null }) item { Summary(stringResource(R.string.skipped_archives)) }
            for (group in groups) if (group.problem != null) item {
                Column(Modifier.padding(16.dp, 8.dp)) {
                    Text(group.file.name)
                    Text(group.problem, style = MaterialTheme.typography.bodySmall)
                    if (group.locked && search.reading == null) TextButton({ model.unlockGroup(group) }) { Text(stringResource(R.string.enter_password)) }
                }
            }
        }
    }
}

internal class ArchiveRows(
    val open: ArchiverModel.OpenArchive, val shown: List<Entry>, val searching: Boolean, val totals: Map<String, Listing.Totals>?, val found: List<Entry>?,
    val states: Map<String, Revision.State>,
)

@Composable
internal fun archiveRows(model: ArchiverModel, original: ArchiverModel.OpenArchive, revision: Revision?): ArchiveRows {
    val preview by key(revision) { produceState<Pair<List<Entry>, Map<String, Revision.State>>?>(null) {
        if (revision != null) value = withContext(Dispatchers.Default) {
            revision.rows.map { ensureActive(); it.entry } to revision.states()
        }
    } }
    val open = remember(original, preview) { preview?.let { original.copy(content = original.content.copy(entries = it.first)) } ?: original }
    val finding = open.finding
    val wanted = finding?.trim().orEmpty()
    var here by remember(open.content, open.path, model.folders.order) { mutableStateOf<List<Entry>?>(null) }
    var totals by remember(open.content, open.path) { mutableStateOf<Map<String, Listing.Totals>?>(null) }
    // There may be hundreds of thousands of files to go through. Null until the first ones come.
    val order = model.folders.order
    LaunchedEffect(open.content, open.path, order) {
        here = withContext(Dispatchers.Default) { open.shown(order) }
        totals = withContext(Dispatchers.Default) { Listing.totals(open.content.entries, open.path) }
    }
    var found by remember(open.content, order, wanted) { mutableStateOf<List<Entry>?>(null) }
    LaunchedEffect(open.content, order, wanted) {
        if (wanted.isEmpty()) return@LaunchedEffect
        delay(200)
        found = withContext(Dispatchers.Default) { open.found(order) }
    }
    val shown = if (wanted.isEmpty()) here.orEmpty() else found.orEmpty()
    val searching = if (wanted.isEmpty()) here == null else found == null
    return ArchiveRows(open, shown, searching, totals, found, preview?.second.orEmpty())
}

private fun above(model: ArchiverModel, open: ArchiverModel.OpenArchive): List<Pair<String, () -> Unit>> {
    // The archives this one was found in come first.
    val outer = generateSequence(open.outer) { it.outer }.toList().asReversed().map { it.source.name to { model.goOut(it) } }
    if (open.path.isEmpty()) return outer
    val names = open.path.split('/').dropLast(1)
    return outer + (open.source.name to { model.goTo("") }) + names.mapIndexed { i, name -> name to { model.goTo(names.take(i + 1).joinToString("/")) } }
}

@Composable
internal fun ArchiveTop(model: ArchiverModel, open: ArchiverModel.OpenArchive, rows: ArchiveRows, extra: (@Composable MoreScope.() -> Unit)?, menu: @Composable MoreScope.() -> Unit, switch: @Composable () -> Unit, frame: Frame) {
    val finding = open.finding
    val wanted = finding?.trim().orEmpty()
    val shown = rows.shown
    val picking = model.selected.isNotEmpty()
    if (picking) PickedBar(model, remember(shown) { shown.map { it.path } }, {
        if (model.safes.changeable(open)) {
            model.selected.singleOrNull()?.let { item(R.string.rename, Icons.Outlined.DriveFileRenameOutline) { model.safes.naming = it } }
            item(R.string.safe_remove, Icons.Outlined.RemoveCircleOutline) { model.safes.removing = model.selected }
        }
        menu()
    }) {
        switch()
        val single = model.selected.singleOrNull()
        if (wanted.isNotEmpty() && single != null) Tool(Icons.Outlined.FolderOpen, stringResource(R.string.show_in_folder)) { model.reveal(single) }
    }
    else frame(open.path.substringAfterLast('/').ifEmpty { open.content.safe?.snapshot?.let { shotTitle(it) } ?: open.source.name }, above(model, open)) {
        switch()
        Tool(if (finding == null) Icons.Outlined.Search else Icons.Outlined.SearchOff, stringResource(if (finding == null) R.string.find else R.string.stop_finding)) {
            model.find(if (finding == null) "" else null)
        }
        OrderButton(model.folders.order, model.folders::sortBy)
        if (extra == null) ViewButton(model)
        More {
            extra?.invoke(this)
            menu()
            if (model.active.revision != null) {
                if (model.actions.carried?.copy == true) item(R.string.copy_here, Icons.Outlined.ContentPaste, model.making::pasteIntoCopy)
                item(R.string.end_changes, Icons.Outlined.Close, model.making::leaveRevision)
                return@More
            }
            if (open.content.safe == null) item(R.string.change_zip, Icons.Outlined.Edit, model.making::revise)
            else {
                if (model.safes.changeable(open)) item(R.string.new_folder, Icons.Outlined.CreateNewFolder) { model.safes.naming = "" }
                if (open.outer == null) item(R.string.safe_open_menu, Icons.Outlined.Lock, model.safes::show)
            }
            if (open.source.appFile()) item(R.string.install, Icons.Outlined.InstallMobile) {
                model.work(R.string.opening) { model.installs.review(open.source) {} }
            }
            item(R.string.test, Icons.Outlined.Verified) { model.checking.test() }
            val shared by key(open.source) { produceState(emptyList<File>()) { value = withContext(Dispatchers.IO) { model.shared(open.source) } } }
            if (shared.size > 1) item(R.string.compress_now, Icons.Outlined.FolderZip) { model.making.compressShared(shared) }
        }
    }
}

@Composable
internal fun ArchiveBottom(model: ArchiverModel, open: ArchiverModel.OpenArchive, rows: ArchiveRows) {
    model.active.revision?.let { Changes(model, it); return }
    val context = LocalContext.current
    val finding = open.finding
    val found = rows.found
    val shown = rows.shown
    val selected = model.selected
    val picking = selected.isNotEmpty()
    val flat = model.flat
    val hits = found
    var take by remember(open, selected, hits, flat) { mutableStateOf<ArchiverModel.Extraction?>(null) }
    LaunchedEffect(open, selected, hits, flat) {
        take = withContext(Dispatchers.Default) { open.extraction(selected, hits, flat) }
    }
    val plan = take
    val target by key(plan) { produceState<File?>(null, model.result) {
        if (plan != null) value = withContext(Dispatchers.IO) { model.extracting.destination(open, plan.paths, plan.flat) }
    } }
    val need by key(plan) { produceState<Extracting.Need?>(null) { if (plan != null) value = model.extracting.need(open, plan.paths) } }
    val place = RowAction(R.string.another_folder, Icons.Outlined.FolderOpen, plan != null && target != null) { model.pickFolder(plan) }
    val unpack = RowAction(R.string.extract_all, Icons.Outlined.Unarchive, plan != null) { plan?.let { model.extracting.extract(it) } }
    val layout = RowAction(R.string.flat, if (flat) Icons.Outlined.CheckBox else Icons.Outlined.CheckBoxOutlineBlank) { model.flat = !flat }
    val where = @Composable { modifier: Modifier ->
        target?.let { Where(it, modifier, model.folders.hasAccess, place.act) }
    }
    val extract = @Composable { modifier: Modifier ->
        Button(unpack.act, modifier, enabled = unpack.enabled) {
            Text(when {
                picking -> stringResource(R.string.extract_selected, model.selected.size)
                finding != null && found != null -> stringResource(R.string.extract_found, shown.size)
                finding != null -> stringResource(R.string.extract_all)
                open.path.isNotEmpty() -> stringResource(R.string.extract_folder)
                else -> stringResource(R.string.extract_all)
            })
        }
    }
    Bottom {
        if (picking) RowMenu(listOfNotNull(unpack, place.takeIf { model.folders.hasAccess }, layout.takeIf { plan?.spread == true }))
        need?.let { need ->
            val lacks = need.size > need.free
            if (picking || finding != null || lacks) Text(
                listOfNotNull(
                    pluralStringResource(R.plurals.files, need.files, need.files), size(context, need.size).let { if (need.unknown) stringResource(R.string.at_least, it) else it },
                    stringResource(R.string.free, size(context, need.free)), if (lacks) stringResource(R.string.lacks, size(context, need.size - need.free)) else null,
                ).joinToString(" · "),
                color = if (lacks) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall,
            )
        }
        val compact = LocalCompact.current && !largeText()
        val flatten = @Composable { Row(Modifier.toggleable(model.flat, role = Role.Checkbox) { layout.act() }.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
            Checkbox(model.flat, null, Modifier.padding(end = 12.dp)); Text(stringResource(R.string.flat))
        } }
        if (compact) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                where(Modifier.weight(1f))
                if (plan?.spread == true) flatten()
                if (!picking && (finding != null || open.path.isNotEmpty()))
                    OutlinedButton({ model.extracting.extract(paths = emptyList()) }) { Text(stringResource(R.string.extract_whole)) }
                extract(Modifier)
            }
            return@Bottom
        }
        if (plan?.spread == true) flatten()
        // Inside a folder people mostly want that folder.
        if (!picking && (finding != null || open.path.isNotEmpty())) {
            where(Modifier.fillMaxWidth())
            val whole = @Composable { modifier: Modifier -> OutlinedButton({ model.extracting.extract(paths = emptyList()) }, modifier) { Text(stringResource(R.string.extract_whole)) } }
            if (largeText()) { extract(Modifier.fillMaxWidth()); whole(Modifier.fillMaxWidth()) }
            else Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp)) { whole(Modifier); extract(Modifier.weight(1f)) }
        }
        else if (largeText()) { where(Modifier.fillMaxWidth()); extract(Modifier.fillMaxWidth()) }
        else Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) { where(Modifier.weight(1f)); extract(Modifier) }
    }
}

@Composable
private fun Changes(model: ArchiverModel, revision: Revision) = Bottom {
    if (model.selected.isNotEmpty()) {
        val remove = RowAction(R.string.remove_entry, Icons.Outlined.RemoveCircleOutline) { model.making.edit(false) }
        val restore = RowAction(R.string.put_back, Icons.Outlined.Restore) { model.making.edit(true) }
        RowMenu(listOf(remove, restore))
        Buttons(
            { OutlinedButton(restore.act, it) { Text(stringResource(restore.label)) } },
            { Button(remove.act, it) { Text(stringResource(remove.label)) } },
        )
    } else {
        val counts = revision.counts
        val changed = counts.keys.any { it != Revision.State.Same }
        Text(if (!changed) stringResource(R.string.no_changes) else stringResource(R.string.change_count, counts[Revision.State.New] ?: 0, counts[Revision.State.Replaced] ?: 0,
            counts[Revision.State.Removed] ?: 0), style = MaterialTheme.typography.bodySmall)
        val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments(), model.making::addShared)
        Buttons(
            { OutlinedButton({ if (model.folders.hasAccess) model.making.chooseAdd() else picker.launch(arrayOf("*/*")) }, it) { Text(stringResource(R.string.add_files)) } },
            { Button(model.making::nameCopy, it, enabled = changed) { Text(stringResource(R.string.save_copy)) } },
        )
    }
}

@Composable
internal fun ArchiveList(model: ArchiverModel, panel: Panel, rows: ArchiveRows, crumbs: Boolean, drag: Drag) {
    val open = rows.open
    val context = LocalContext.current
    val finding = open.finding
    val wanted = finding?.trim().orEmpty()
    val held = remember(open.content) { arrayOfNulls<ArchiveRows>(1) }
    val searching = rows.searching
    val before = if (searching && wanted.isEmpty() && !slow(open.path, HOLD)) held[0] else null
    SideEffect { if (!searching && wanted.isEmpty()) held[0] = rows }
    val display = before ?: rows
    val shown = display.shown
    val totals = display.totals
    val detailed = model.folders.detailed
    val picking = panel.selected.isNotEmpty()
    val keys = LocalKeys.current
    if (crumbs && (picking || finding == null && (open.outer != null || open.path.isNotEmpty())))
        Crumbs(above(model, open), current = open.path.substringAfterLast('/').ifEmpty { open.source.name })
    ListTools {
        if (finding != null) SearchField(finding, picking, panel === model.active, { model.activate(panel) }) { model.activate(panel); model.find(it) }
        if (searching) SlowRead(Triple(open.source, open.path, wanted))
        else if (shown.isNotEmpty() && wanted.isNotEmpty()) Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp), Arrangement.SpaceBetween, Alignment.CenterVertically) {
            Text(stringResource(R.string.found, shown.size), color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (!picking) TextButton({ model.activate(panel); model.pick(shown.map { it.path }) }) { Text(stringResource(R.string.pick_found, shown.size)) }
        }
        if (panel.revision == null) open.content.encoding?.let {
            // One under the other when they do not fit: past the edge nobody would look for the button.
            FlowRow {
                Encodings(it, open.content.samples, R.string.names, R.string.names_title, { encoding -> model.activate(panel); model.chooseEncoding(encoding) })
                AssistChip({ model.activate(panel); model.making.askRenew() }, { Text(stringResource(R.string.renew)) }, Modifier.padding(horizontal = 16.dp))
            }
        }
        if (detailed) {
            val text by key(open.content) { produceState("") { value = withContext(Dispatchers.IO) { summary(context, open.source, open.content.entries) } } }
            if (text.isNotEmpty()) Summary(text)
        }
    }
    if (shown.isEmpty()) {
        SideEffect { drag.state = null }
        if (!searching) Nothing(stringResource(if (wanted.isEmpty()) R.string.empty else R.string.not_found), Modifier)
    }
    else key(open.source, display.open.path, wanted) {
        val state = panel.list(display.open.listKey)
        val paths = remember(shown) { paths(shown.size) { shown[it].path } }
        val list = keyList(model, panel, display.open.listKey, state, paths) { model.showing.openEntry(shown[it], shown) }
        Runner(state, Modifier.fillMaxSize(), { shown.getOrNull(it)?.path?.substringAfterLast('/') }) { LazyColumn(with(drag) { Modifier.fillMaxSize().track(state) }, state) {
            items(shown, key = { it.path }, contentType = { 0 }) { entry ->
                val inside = totals?.get(entry.path)
                val bytes = if (entry.isFolder) inside?.size else entry.size
                FileRow(
                    entry.path.substringAfterLast('/'), entry.isFolder,
                    details = when {
                        entry.isFolder && (totals == null || wanted.isNotEmpty() && inside == null) -> ""
                        entry.isFolder -> (inside?.files ?: 0).let { pluralStringResource(R.plurals.files, it, it) }
                        wanted.isNotEmpty() -> entry.path.substringBeforeLast('/', "")
                        detailed -> facts(entry)
                        else -> entry.modified.orEmpty()
                    },
                    size = if (bytes == null || entry.isFolder && !detailed && model.folders.order.by != ArchiverModel.By.Size) "" else if (detailed) exactSize(bytes) else size(context, bytes),
                    change = display.states[entry.path], modifier = Modifier.row(list, model, entry.path), locked = entry.encrypted, detailed = detailed, picked = if (picking) panel.isPicked(entry.path) else null, onPick = { model.activate(panel); model.toggle(entry.path) }, onHold = { model.activate(panel); model.hold(entry.path, paths) },
                ) { model.activate(panel); if (picking && !keys.mouse) model.toggle(entry.path) else model.showing.openEntry(entry, shown) }
            }
        } }
    }
}

/** Where the files go, and a way to change it. Without the access to all files there is only one place. */
@Composable
fun Where(target: File, modifier: Modifier, changeable: Boolean, change: () -> Unit) =
    Column(modifier.clip(MaterialTheme.shapes.small).clickable(changeable, role = Role.Button, onClick = change).heightIn(min = 48.dp).padding(4.dp), Arrangement.Center) {
        Text(stringResource(R.string.goes_to, place(target)), style = MaterialTheme.typography.bodyMedium, maxLines = if (LocalCompact.current) 1 else 2, overflow = TextOverflow.MiddleEllipsis)
        if (changeable) Text(stringResource(R.string.another_folder), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
    }

/** 2026-12-30 19:22 · 28% · Deflate · 1A2B3C4D */
private fun facts(entry: Entry): String {
    val size = entry.size ?: 0
    return listOfNotNull(entry.modified, entry.packed?.takeIf { size > 0 }?.let { "${it * 100 / size}%" }, entry.method, entry.crc).joinToString(" · ")
}

/** 7Z · 311 · 19 MB → 6 MB · 32% · LZMA2 */
private suspend fun summary(context: Context, source: File, entries: List<Entry>): String {
    var files = 0
    var size = 0L
    val methods = linkedSetOf<String>()
    val job = currentCoroutineContext()
    for (entry in entries) {
        job.ensureActive()
        if (entry.isFolder) continue
        files++
        size += entry.size ?: 0
        if (methods.size < 3) entry.method?.let(methods::add)
    }
    val packed = source.length()
    return listOfNotNull(
        source.extension.uppercase().ifEmpty { null }, context.resources.getQuantityString(R.plurals.files, files, files), size(context, size) + " → " + size(context, packed),
        if (size > 0) "${packed * 100 / size}%" else null, methods.joinToString(", ").ifEmpty { null },
    ).joinToString(" · ")
}

/** Shows a name or a line from this very archive in every encoding: the right one is the one that reads. */
@Composable
fun Encodings(current: NameEncoding, samples: List<String>, @StringRes label: Int, @StringRes title: Int, choose: (NameEncoding) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box(Modifier.padding(horizontal = 16.dp)) {
        AssistChip({ open = true }, { Text(stringResource(label, current.label)) }, leadingIcon = { Icon(Icons.Outlined.Translate, null, Modifier.size(18.dp)) })
    }
    if (open) ModalBottomSheet({ open = false }) {
        val options = remember(samples) {
            NameEncoding.available.map { it to samples.map(it::read) }.sortedBy { (encoding, texts) -> if (encoding == current) 0 else if (texts.any { '\uFFFD' in it }) 2 else 1 }
        }
        // One name may read right by luck. Names from other folders tell for sure.
        var all by remember { mutableStateOf(false) }
        Text(stringResource(title), Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.titleLarge)
        if (samples.isNotEmpty()) Text(stringResource(R.string.names_hint), Modifier.padding(16.dp, 4.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (samples.size > 1 && !all) TextButton({ all = true }, Modifier.padding(horizontal = 4.dp)) { Text(stringResource(R.string.more_samples)) }
        LazyColumn {
            items(options) { (encoding, texts) ->
                Row(
                    Modifier.fillMaxWidth().selectable(encoding == current, role = Role.RadioButton) { open = false; if (encoding != current) choose(encoding) }.heightIn(min = 56.dp).padding(16.dp, 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        texts.take(if (all) texts.size else 1).forEach { Text(it, maxLines = 2, overflow = TextOverflow.MiddleEllipsis) }
                        Text(encoding.label, style = if (texts.isEmpty()) MaterialTheme.typography.bodyLarge else MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
            Bar(model.folders.title(picker.folder), { model.back() }) {
                Tool(Icons.Outlined.CreateNewFolder, stringResource(R.string.new_folder)) { naming = true }
            }
        },
        bottomBar = {
            Bottom {
                Buttons(
                    { OutlinedButton(model::cancelPicking, it) { Text(stringResource(R.string.cancel)) } },
                    { Button(model::placeHere, it) { Text(stringResource(if (model.extracting.extractHere) R.string.extract_here else R.string.this_folder)) } },
                )
            }
        },
        snackbarHost = snackbar,
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            if (picker.folder != model.root) Crumbs(generateSequence(model.folders.up(picker.folder), model.folders::up).toList().asReversed().map { up -> model.folders.title(up) to { model.pickIn(up) } }, current = model.folders.title(picker.folder))
            QuickFolders(model, model::pickIn)
            if (model.readingPicker) SlowRead(picker.folder)
            if (picker.folders.isEmpty()) { if (!model.readingPicker) Nothing(stringResource(R.string.no_folders), Modifier) }
            else LazyColumn(Modifier.fillMaxSize(), model.list("picker/${picker.folder}")) {
                items(picker.folders, key = { it.path }) { FileRow(model.folders.title(it), true, "", card = model.folders.cards.any { card -> card.folder == it }) { model.pickIn(it) } }
            }
        }
    }
    if (naming) {
        var name by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { naming = false },
            title = { Text(stringResource(R.string.new_folder)) },
            text = { OutlinedTextField(name, { name = it }, label = { Text(stringResource(R.string.name)) }, singleLine = true) },
            confirmButton = { TextButton({ naming = false; model.newFolder(name.trim()) }, enabled = Storage.goodName(name)) { Text(stringResource(R.string.ok)) } },
            dismissButton = { TextButton({ naming = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
fun ResultScreen(model: ArchiverModel, result: ArchiverModel.Result, snackbar: @Composable () -> Unit) {
    val context = LocalContext.current
    val sizes by key(result.files) { produceState(emptyList<Long>()) {
        value = withContext(Dispatchers.IO) {
            if (result.created) listOf(result.files.sumOf { ensureActive(); it.length() })
            else result.files.take(FIRST).map { it.length() }
        }
    } }
    Scaffold(
        topBar = { Bar("", { model.back() }) },
        bottomBar = {
            Bottom {
                val folder = @Composable { modifier: Modifier -> Button(model::openPlace, modifier) { Text(stringResource(R.string.open_folder)) } }
                if (result.document) Buttons({ OutlinedButton(model.showing::share, it) { Text(stringResource(R.string.share)) } },
                    { Button({ model.showing.openResult(result.place) }, it) { Text(stringResource(R.string.open)) } })
                else if (result.files.isNotEmpty()) Buttons({ OutlinedButton(model.showing::share, it) { Text(stringResource(R.string.share)) } }, folder)
                else folder(Modifier.fillMaxWidth())
                if (result.document) TextButton(model::openPlace, Modifier.fillMaxWidth()) { Text(stringResource(R.string.open_folder)) }
                else if (result.created) TextButton(model.checking::checkCreated, Modifier.fillMaxWidth()) { Text(stringResource(R.string.test)) }
                if (result.archives.isNotEmpty()) TextButton(model.extracting::throwArchives, Modifier.fillMaxWidth()) { Text(if (result.archives.size > 1) stringResource(R.string.archives_to_trash, result.archives.size) else stringResource(R.string.delete)) }
            }
        },
        snackbarHost = snackbar,
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize().verticalScroll(rememberScrollState()), Arrangement.Center) {
        Column(Modifier.fillMaxWidth().padding(24.dp), Arrangement.spacedBy(8.dp), Alignment.CenterHorizontally) {
            // How to open the pieces of a new archive is advice, not trouble.
            val whole = result.note == null && result.failed.isEmpty() || result.created
            Icon(if (whole) Icons.Outlined.CheckCircle else Icons.Outlined.ErrorOutline, null, Modifier.size(56.dp), if (whole) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary)
            Text(
                if (result.document) stringResource(R.string.doc_ready) else if (result.created) stringResource(R.string.created) else pluralStringResource(R.plurals.extracted, result.files.size, result.files.size),
                style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center,
            )
            result.done?.let { (done, all) -> Text(stringResource(R.string.archives_done, done, all)) }
            Text(place(result.place), textAlign = TextAlign.Center)
            if (result.created) sizes.firstOrNull()?.let { Text(size(context, it), color = MaterialTheme.colorScheme.onSurfaceVariant) }
            result.note?.let { Text(it, Modifier.padding(top = 8.dp), textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            if (result.thrown.isNotEmpty()) {
                Text(
                    if (result.thrown.size == 1) stringResource(R.string.thrown, Trash.DAYS) else stringResource(R.string.thrown_many, result.thrown.size, Trash.DAYS),
                    Modifier.padding(top = 8.dp), textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TextButton(model.extracting::returnArchives) { Text(stringResource(R.string.bring_back)) }
            }
        }
            if (result.failed.isNotEmpty()) {
                Text(stringResource(R.string.not_extracted), Modifier.padding(16.dp, 8.dp).semantics { heading() }, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                result.failed.forEach { (file, why) -> FileRow(file.name, false, why) { model.openArchive(file) } }
                OutlinedButton(model.extracting::extractFailed, Modifier.fillMaxWidth().padding(16.dp, 12.dp)) { Text(stringResource(R.string.retry, result.failed.size)) }
            }
            // What people came for is one tap away.
            if (!result.created) {
                result.files.take(FIRST).forEachIndexed { i, file ->
                    val folder = file.parentFile!!.toRelativeString(result.place)
                    FileRow(file.name, false, folder, size = sizes.getOrNull(i)?.let { size(context, it) }.orEmpty()) { model.showing.openResult(file) }
                }
                if (result.files.size > FIRST) Text(stringResource(R.string.more, result.files.size - FIRST), Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
fun AboutScreen(copy: (String) -> Unit, back: () -> Unit) {
    val context = LocalContext.current
    val sections by produceState(emptyList<Pair<String, String>>()) {
        value = withContext(Dispatchers.IO) {
            context.assets.open("licenses.txt").bufferedReader().readText().removePrefix("=== ").split("\n=== ").map { it.substringBefore('\n') to it.substringAfter('\n').trim() }
        }
    }
    val addons by produceState<List<icu.samoilov.archiver.Addons.Addon>?>(null) { value = withContext(Dispatchers.IO) { icu.samoilov.archiver.Addons.all(context) } }
    var shown by remember { mutableStateOf<String?>(null) }
    Scaffold(topBar = { Bar(stringResource(R.string.about), back) }) { padding ->
        LazyColumn(Modifier.padding(padding).fillMaxSize()) {
            item {
                Column(Modifier.padding(16.dp), Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineSmall)
                    Text(stringResource(R.string.version, remember { context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty() }))
                }
                val address = stringResource(R.string.source_address)
                Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClickLabel = stringResource(R.string.copy_address)) { copy("https://$address") }
                    .heightIn(min = 48.dp).padding(16.dp, 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.source_code))
                        Text(address, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Icon(Icons.Outlined.ContentCopy, null)
                }
                Text(stringResource(R.string.settings), Modifier.padding(start = 16.dp, top = 16.dp).semantics { heading() }, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                var music by remember { mutableStateOf(icu.samoilov.archiver.Music.shown(context)) }
                Row(Modifier.fillMaxWidth().toggleable(music, role = Role.Switch) { music = it; icu.samoilov.archiver.Music.show(context, it) }.padding(16.dp, 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).padding(end = 16.dp)) {
                        Text(stringResource(R.string.music_switch))
                        Text(stringResource(R.string.music_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(music, null)
                }
                Text(stringResource(R.string.addons), Modifier.padding(start = 16.dp, top = 16.dp).semantics { heading() }, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                if (addons?.isEmpty() == true) Text(stringResource(R.string.addons_none), Modifier.padding(16.dp, 8.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                for (addon in addons.orEmpty()) ListItem({ Text(addon.label) }, supportingContent = { Text(listOfNotNull(addon.version, addon.about).joinToString(" · ")) })
                Text(stringResource(R.string.licenses), Modifier.padding(start = 16.dp, top = 16.dp).semantics { heading() },
                    style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
            }
            items(sections) { (title, text) ->
                Column(Modifier.fillMaxWidth().clickable(role = Role.Button) { shown = if (shown == title) null else title }) {
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(16.dp, 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(title, Modifier.weight(1f))
                        Icon(if (shown == title) Icons.Outlined.ExpandMore else Icons.Outlined.ChevronRight, null)
                    }
                    if (shown == title) Text(text, Modifier.padding(16.dp, 0.dp, 16.dp, 16.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    HorizontalDivider()
                }
            }
        }
    }
}
