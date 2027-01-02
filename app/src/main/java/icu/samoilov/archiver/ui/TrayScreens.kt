package icu.samoilov.archiver.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import icu.samoilov.archiver.ArchiverModel
import icu.samoilov.archiver.FreshView
import icu.samoilov.archiver.Preview
import icu.samoilov.archiver.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** Two ways on from the first screen. The tray is there only with something on it. */
@Composable
internal fun HomeLinks(model: ArchiverModel) = FlowRow(Modifier.padding(horizontal = 16.dp), Arrangement.spacedBy(8.dp)) {
    AssistChip(model.tray::fresh, { Text(stringResource(R.string.fresh)) }, leadingIcon = { Icon(Icons.Outlined.Schedule, null, Modifier.size(18.dp)) })
    val count = model.tray.files.size
    if (count > 0) AssistChip(model.tray::show, { Text(stringResource(R.string.tray_count, count)) }, leadingIcon = { Icon(Icons.Outlined.Inbox, null, Modifier.size(18.dp)) })
}

@Composable
internal fun TrayScreen(model: ArchiverModel, snackbar: @Composable () -> Unit) {
    val tray = model.tray
    val there = tray.there
    val about by produceState(emptyMap<File, Long?>(), there) { value = withContext(Dispatchers.IO) { there.associateWith { if (it.isDirectory) null else it.length() } } }
    val onlyFiles = there.isNotEmpty() && there.all { about[it] != null }
    val pdf = onlyFiles && (there.all { Preview.isPicture(it.name) } || there.size > 1 && there.all { Preview.isPdf(it.name) })
    Scaffold(
        topBar = { Bar(stringResource(R.string.tray), model.tools::back) { if (tray.files.isNotEmpty()) Tool(Icons.Outlined.ClearAll, stringResource(R.string.tray_clear), act = tray::clear) } },
        bottomBar = { if (there.isNotEmpty()) Bottom {
            Row(Modifier.fillMaxWidth().padding(bottom = 4.dp)) {
                if (model.link.there) Act(RowAction(R.string.shortcut_devices, Icons.Outlined.Devices, act = tray::send))
                if (onlyFiles) Act(RowAction(R.string.share, Icons.Outlined.Share, act = tray::share))
                if (pdf) Act(RowAction(if (there.all { Preview.isPdf(it.name) }) R.string.doc_join else R.string.doc_make, Icons.Outlined.PictureAsPdf, act = tray::pdf))
            }
            Button(tray::compress, Modifier.fillMaxWidth()) { Text(stringResource(R.string.compress, there.size)) }
        } },
        snackbarHost = snackbar,
    ) { padding ->
        LazyColumn(Modifier.padding(padding).fillMaxSize()) {
            item("about") { Summary(stringResource(if (tray.files.isEmpty()) R.string.tray_none else R.string.tray_about)) }
            if (tray.missing.any { it in tray.files }) item("gone") { Summary(stringResource(R.string.tray_gone, tray.files.count { it in tray.missing })) }
            items(tray.files, key = { it.path }) { file ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) {
                        FileRow(file.name, file in about && about[file] == null, place(file.parentFile!!), size = about[file]?.let { size(LocalContext.current, it) }.orEmpty()) { if (file in there && about[file] != null) tray.open(file) else model.tools.show(file) }
                    }
                    IconButton({ tray.remove(file) }) { Icon(Icons.Outlined.Close, stringResource(R.string.tray_off)) }
                }
            }
        }
    }
}

@Composable
internal fun FreshScreen(model: ArchiverModel, tool: FreshView, snackbar: @Composable () -> Unit) {
    val context = LocalContext.current
    val picked = tool.picked
    val files = tool.files
    fun toggle(path: String) { tool.picked = if (path in picked) picked - path else picked + path }
    Scaffold(
        topBar = { Bar(stringResource(R.string.fresh), { if (picked.isNotEmpty()) tool.picked = emptySet() else model.tools.back() }) },
        bottomBar = { if (picked.isNotEmpty()) Bottom {
            val chosen = files.orEmpty().map { it.file }.filter { it.path in picked }
            Row(Modifier.fillMaxWidth()) {
                if (model.link.there) Act(RowAction(R.string.shortcut_devices, Icons.Outlined.Devices) { model.link.show(chosen) })
                Act(RowAction(R.string.share, Icons.Outlined.Share) { model.showing.shareSelected(chosen) })
                chosen.singleOrNull()?.let { Act(RowAction(R.string.show_in_folder, Icons.Outlined.FolderOpen) { model.tools.show(it) }) }
                Act(RowAction(R.string.tray_add, Icons.Outlined.Inbox) { model.tray.add(chosen); tool.picked = emptySet() })
            }
        } },
        snackbarHost = snackbar,
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            if (files == null) SlowRead(tool)
            else LazyColumn(Modifier.fillMaxSize()) {
                item("about") { Summary(stringResource(if (files.isEmpty()) R.string.fresh_none else R.string.fresh_about)) }
                items(files, key = { it.file.path }) { found ->
                    val file = found.file
                    FileRow(file.name, false, date(context, found.added) + " · " + place(file.parentFile!!), size = size(context, found.size), picked = if (picked.isEmpty()) null else file.path in picked, onPick = { toggle(file.path) }) {
                        if (picked.isEmpty()) model.tray.open(file) else toggle(file.path)
                    }
                }
            }
        }
    }
}
