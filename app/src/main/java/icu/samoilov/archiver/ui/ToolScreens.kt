@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package icu.samoilov.archiver.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import icu.samoilov.archiver.ArchiverModel
import icu.samoilov.archiver.Preview
import icu.samoilov.archiver.R
import icu.samoilov.archiver.SeekView
import icu.samoilov.archiver.CarveView
import icu.samoilov.archiver.MendView
import icu.samoilov.archiver.Renames
import icu.samoilov.archiver.Tools
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

@Composable
internal fun ToolScreen(model: ArchiverModel, tool: Tools.Tool, snackbar: @Composable () -> Unit) = when (tool) {
    is Tools.RoomView -> RoomScreen(model, tool, snackbar)
    is Tools.TwinsView -> TwinsScreen(model, tool, snackbar)
    is Tools.RenameView -> RenameScreen(model, tool, snackbar)
    is Tools.ParcelView -> ParcelScreen(model, tool, snackbar)
    is Tools.Toolbox -> ToolboxScreen(model, tool, snackbar)
    is icu.samoilov.archiver.LinkView -> LinkScreen(model, tool, snackbar)
    is icu.samoilov.archiver.SafeView -> SafeScreen(model, tool, snackbar)
    is MendView -> MendScreen(model, tool, snackbar)
    is CarveView -> CarveScreen(model, tool, snackbar)
    is SeekView -> SeekScreen(model, tool, snackbar)
    is Tools.LogView -> LogScreen(model, tool, snackbar)
    is Tools.DiffView -> DiffScreen(model, tool, snackbar)
    is Tools.LookView -> LookScreen(model, tool, snackbar)
    is Tools.TidyView -> TidyScreen(model, tool, snackbar)
    is icu.samoilov.archiver.TrayView -> TrayScreen(model, snackbar)
    is icu.samoilov.archiver.FreshView -> FreshScreen(model, tool, snackbar)
}

@Composable
private fun RoomScreen(model: ArchiverModel, tool: Tools.RoomView, snackbar: @Composable () -> Unit) {
    val context = LocalContext.current
    var files by remember { mutableStateOf(false) }
    val found = tool.found
    val sizes = found?.children.orEmpty()
    val total = sizes.values.sumOf { it ?: 0 }
    val free by key(tool) { produceState<Long?>(null) { value = withContext(Dispatchers.IO) { tool.folder.usableSpace } } }
    Scaffold(
        topBar = { Bar(stringResource(R.string.room), model.tools::back) { if (tool.running) TextButton(model.tools::stop) { Text(stringResource(R.string.stop_search)) } } },
        snackbarHost = snackbar,
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            Column(Modifier.padding(16.dp, 0.dp, 16.dp, 8.dp)) {
                Text(place(tool.folder), style = MaterialTheme.typography.titleMedium)
                Text(size(context, total) + free?.let { " · " + stringResource(R.string.free, size(context, it)) }.orEmpty(), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (tool.running) LinearProgressIndicator(Modifier.fillMaxWidth())
            PrimaryTabRow(if (files) 1 else 0) {
                Tab(!files, { files = false }, text = { Text(stringResource(R.string.room_inside)) })
                Tab(files, { files = true }, text = { Text(stringResource(R.string.room_files)) })
            }
            val denied = found?.unreadable.orEmpty()
            LazyColumn(Modifier.fillMaxSize()) { // No keys: while it counts, the largest are to stay in sight.
                if (files) items(found?.biggest.orEmpty()) { item ->
                    Share(item.size, total) {
                        FileRow(item.file.name, false, item.file.parentFile!!.toRelativeString(tool.folder), size = size(context, item.size)) { model.tools.show(item.file) }
                    }
                } else {
                    items(sizes.entries.sortedByDescending { it.value ?: -1 }) { (file, bytes) ->
                        val folder = bytes == null || file in found!!.folders
                        Share(bytes ?: 0, total) {
                            FileRow(file.name, folder, if (bytes == null) stringResource(R.string.no_entry) else if (total > 0) "${bytes * 100 / total} %" else "", size = bytes?.let { size(context, it) }.orEmpty()) {
                                if (folder && bytes != null) model.tools.room(file) else if (bytes != null) model.tools.show(file)
                            }
                        }
                    }
                }
                if (denied.isNotEmpty()) item("denied") { Denied(denied, tool.folder) }
                if (!tool.running && sizes.isEmpty()) item("empty") { Text(stringResource(R.string.empty), Modifier.padding(16.dp)) }
            }
        }
    }
}

@Composable
private fun Share(part: Long, whole: Long, row: @Composable () -> Unit) = Column {
    row()
    if (whole > 0) LinearProgressIndicator({ (part.toFloat() / whole).coerceIn(0f, 1f) }, Modifier.fillMaxWidth().padding(68.dp, 0.dp, 16.dp, 4.dp), gapSize = 0.dp, drawStopIndicator = {})
}

/** Said aloud: a folder that could not be read is not an empty one. */
@Composable
private fun Denied(folders: Set<File>, top: File) = Column(Modifier.padding(16.dp)) {
    Text(stringResource(R.string.not_counted), style = MaterialTheme.typography.titleSmall)
    folders.take(20).forEach { Text(it.toRelativeString(top).ifEmpty { it.name }, style = MaterialTheme.typography.bodySmall) }
    if (folders.size > 20) Text(stringResource(R.string.more, folders.size - 20), style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun TwinsScreen(model: ArchiverModel, tool: Tools.TwinsView, snackbar: @Composable () -> Unit) {
    val context = LocalContext.current
    val tools = model.tools
    val groups = tool.groups
    Scaffold(
        topBar = { Bar(stringResource(R.string.twins), tools::back) {
            if (!groups.isNullOrEmpty()) More {
                item(R.string.twins_newest, Icons.Outlined.Checklist) { tools.markAll(tool, true) }
                item(R.string.twins_oldest, Icons.Outlined.Checklist) { tools.markAll(tool, false) }
                if (tool.marked > 0) item(R.string.drop_picked, Icons.Outlined.Close) { tools.unmark(tool) }
            }
        } },
        bottomBar = {
            if (tool.marked > 0 || tool.thrown.isNotEmpty()) Bottom {
                if (tool.marked > 0) Button({ tools.throwTwins(tool) }, Modifier.fillMaxWidth()) { Text(stringResource(R.string.twins_throw, tool.marked, size(context, tool.freed))) }
                else Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.in_trash, tool.thrown.size), Modifier.weight(1f))
                    TextButton({ tools.undoTwins(tool) }) { Text(stringResource(R.string.bring_back)) }
                }
            }
        },
        snackbarHost = snackbar,
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            Text(place(tool.folder), Modifier.padding(16.dp, 0.dp, 16.dp, 8.dp), style = MaterialTheme.typography.titleMedium)
            if (groups == null) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Summary(tool.now.orEmpty())
                return@Column
            }
            if (groups.isEmpty() && tool.unreadable.isEmpty()) { Nothing(stringResource(R.string.no_twins), Modifier); return@Column }
            if (groups.isNotEmpty()) Text(stringResource(R.string.twins_hint, size(context, groups.sumOf { it.waste })), Modifier.padding(16.dp, 0.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            LazyColumn(Modifier.fillMaxSize()) {
                for (group in groups) {
                    item("group " + group.files.first().path) {
                        Text(pluralStringResource(R.plurals.twins_group, group.files.size, group.files.size, size(context, group.size)), Modifier.padding(16.dp, 16.dp, 16.dp, 4.dp).semantics { heading() },
                            color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleSmall)
                    }
                    items(group.files, key = { it.path }) { file ->
                        val modified by key(tool, file) { produceState<Long?>(null) { value = withContext(Dispatchers.IO) { file.lastModified() } } }
                        val path = file.parentFile!!.toRelativeString(tool.folder).ifEmpty { place(tool.folder) }
                        val picture = Preview.isPicture(file.name)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.weight(1f)) {
                                FileRow(file.name, false, path + modified?.let { " · " + date(context, it) }.orEmpty(), picked = file in group.marked, onPick = { tools.mark(tool, group, file) }) { tools.mark(tool, group, file) }
                            }
                            if (picture) modified?.let { Thumbnail(file, it) }
                            IconButton({ tools.show(file) }) { Icon(Icons.Outlined.FolderOpen, stringResource(R.string.show_in_folder)) }
                        }
                    }
                }
                if (tool.unreadable.isNotEmpty()) item("denied") { Denied(tool.unreadable, tool.folder) }
            }
        }
    }
}

@Composable
private fun RenameScreen(model: ArchiverModel, tool: Tools.RenameView, snackbar: @Composable () -> Unit) {
    val tools = model.tools
    val rows = tool.rows
    val done = tool.done
    Scaffold(
        Modifier.imePadding(),
        topBar = { Bar(stringResource(R.string.rename_group, tool.files.size), tools::back) },
        bottomBar = {
            Bottom {
                if (done != null) {
                    Text(stringResource(R.string.renamed, tool.changes))
                    Buttons({ OutlinedButton({ tools.undoNames(tool) }, it) { Text(stringResource(R.string.names_undo)) } }, { Button(tools::close, it) { Text(stringResource(R.string.ok)) } })
                } else {
                    val wrong = rows.orEmpty().count { it.problem != null }
                    if (wrong > 0) Text(stringResource(R.string.names_wrong, wrong), color = MaterialTheme.colorScheme.error)
                    Button({ tools.apply(tool) }, Modifier.fillMaxWidth(), enabled = tool.ready) { Text(stringResource(R.string.rename_do, tool.changes)) }
                }
            }
        },
        snackbarHost = snackbar,
    ) { padding ->
        LazyColumn(Modifier.padding(padding).fillMaxSize()) {
            if (done == null) item("rule") { Rule(tool.rule) { tools.change(tool, it) } }
            // What is wrong comes first: it may be the last of a thousand.
            items(rows.orEmpty().sortedBy { it.problem == null }, key = { it.file.path }) { row ->
                Column(Modifier.fillMaxWidth().padding(16.dp, 8.dp)) {
                    Text(row.file.name, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                    val problem = row.problem
                    Text(if (row.unchanged && problem == null) stringResource(R.string.name_same) else "→ " + row.name, color = if (problem == null) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error)
                    if (problem != null) Text(stringResource(problem.label()), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
                HorizontalDivider()
            }
        }
    }
}

@StringRes
private fun Renames.Problem.label() = when (this) {
    Renames.Problem.Empty -> R.string.name_empty
    Renames.Problem.Forbidden -> R.string.name_bad
    Renames.Problem.LongName -> R.string.name_long
    Renames.Problem.Group -> R.string.name_twice
    Renames.Problem.Taken -> R.string.exists
}

@Composable
private fun Rule(rule: Renames.Rule, change: (Renames.Rule) -> Unit) = Column(Modifier.padding(16.dp, 0.dp, 16.dp, 8.dp), Arrangement.spacedBy(8.dp)) {
    @Composable
    fun field(@StringRes label: Int, value: String, modifier: Modifier, digits: Boolean = false, set: (String) -> Unit) = OutlinedTextField(
        value, set, modifier, label = { Text(stringResource(label), maxLines = 1) }, singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = if (digits) KeyboardType.Number else KeyboardType.Text),
    )
    @Composable
    fun pair(first: @Composable (Modifier) -> Unit, second: @Composable (Modifier) -> Unit) =
        if (largeText()) { first(Modifier.fillMaxWidth()); second(Modifier.fillMaxWidth()) }
        else Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { first(Modifier.weight(1f)); second(Modifier.weight(1f)) }
    pair({ field(R.string.rule_find, rule.find, it) { text -> change(rule.copy(find = text)) } }, { field(R.string.rule_replace, rule.replace, it) { text -> change(rule.copy(replace = text)) } })
    pair({ field(R.string.rule_before, rule.prefix, it) { text -> change(rule.copy(prefix = text)) } }, { field(R.string.rule_after, rule.suffix, it) { text -> change(rule.copy(suffix = text)) } })
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(rule.fresh, { change(rule.copy(fresh = !rule.fresh)) }, { Text(stringResource(R.string.rule_fresh)) })
        val counter = rule.counter
        FilterChip(counter != null, { change(rule.copy(counter = if (counter == null) Renames.Counter(digits = 3) else null)) }, { Text(stringResource(R.string.rule_number)) })
        for ((case, label) in listOf(Renames.Case.Lower to R.string.rule_lower, Renames.Case.Upper to R.string.rule_upper, Renames.Case.First to R.string.rule_first))
            FilterChip(rule.case == case, { change(rule.copy(case = case.takeIf { rule.case != case })) }, { Text(stringResource(label)) })
        FilterChip(rule.date != null, { change(rule.copy(date = if (rule.date == null) Renames.Date.Day else null)) }, { Text(stringResource(R.string.rule_date)) })
        if (rule.date != null) FilterChip(rule.date == Renames.Date.Time, { change(rule.copy(date = if (rule.date == Renames.Date.Time) Renames.Date.Day else Renames.Date.Time)) }, { Text(stringResource(R.string.rule_time)) })
    }
    rule.counter?.let { counter ->
        pair(
            { field(R.string.rule_from, counter.start.toString(), it, digits = true) { text -> change(rule.copy(counter = counter.copy(start = text.filter(Char::isDigit).take(6).toIntOrNull() ?: 0))) } },
            { field(R.string.rule_digits, counter.digits.toString(), it, digits = true) { text -> change(rule.copy(counter = counter.copy(digits = (text.filter(Char::isDigit).takeLast(1).toIntOrNull() ?: 1).coerceIn(1, 9)))) } },
        )
    }
}
