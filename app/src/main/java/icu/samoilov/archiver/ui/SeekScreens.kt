@file:OptIn(ExperimentalMaterial3Api::class)

package icu.samoilov.archiver.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import icu.samoilov.archiver.ArchiverModel
import icu.samoilov.archiver.R
import icu.samoilov.archiver.SeekView
import icu.samoilov.archiver.Tools
import icu.samoilov.archiver.engine.Grep
import icu.samoilov.archiver.engine.LogSummary

@Composable
private fun where(place: String): String {
    val rest = place.drop(1)
    return when (place.firstOrNull()) {
        'l' -> stringResource(R.string.place_line, rest)
        'p' -> stringResource(R.string.place_paragraph, rest)
        's' -> stringResource(R.string.place_slide, rest)
        'n' -> stringResource(R.string.place_notes, rest)
        'g' -> stringResource(R.string.place_page, rest)
        'h' -> stringResource(R.string.place_head)
        'f' -> stringResource(R.string.place_foot)
        'm' -> stringResource(R.string.place_comment)
        else -> rest
    }
}

@Composable
internal fun SeekScreen(model: ArchiverModel, tool: SeekView, snackbar: @Composable () -> Unit) {
    val keyboard = LocalFocusManager.current
    val focus = remember { FocusRequester() }
    val start = { keyboard.clearFocus(); tool.seek() }
    Scaffold(
        modifier = Modifier.imePadding(),
        topBar = { Bar(stringResource(R.string.seek), model.tools::back) { if (tool.percent != null) TextButton(tool::stop) { Text(stringResource(R.string.stop_search)) } } },
        snackbarHost = snackbar,
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            if (tool.asked == null) LaunchedEffect(Unit) { focus.requestFocus() }
            OutlinedTextField(tool.text, { tool.text = it.take(200) }, Modifier.fillMaxWidth().padding(16.dp, 0.dp, 16.dp, 8.dp).focusRequester(focus), singleLine = true,
                label = { Text(stringResource(R.string.seek_text)) }, keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = { start() }),
                trailingIcon = { Tool(Icons.Outlined.Search, stringResource(R.string.seek_start)) { start() } })
            tool.percent?.let { percent -> LinearProgressIndicator({ percent / 100f }, Modifier.fillMaxWidth()) }
            LazyColumn(Modifier.fillMaxSize(), model.tools.let { rememberLazyListState() }) {
                item("about") {
                    Column {
                        if (tool.folder != null) Summary(place(tool.folder))
                        if (tool.asked == null) Summary(stringResource(R.string.seek_about))
                        else if (tool.groups.isNotEmpty()) Summary(stringResource(R.string.seek_result, tool.groups.size, tool.groups.sumOf { it.hits.size + it.more }))
                        else if (tool.percent == null) Text(stringResource(R.string.seek_none), Modifier.padding(16.dp))
                        if (tool.cut) Summary(stringResource(R.string.seek_cut))
                        if (tool.blind > 0) Summary(stringResource(R.string.seek_blind, tool.blind))
                    }
                }
                for ((n, group) in tool.groups.withIndex()) {
                    item("g$n", "group") {
                        Row(Modifier.fillMaxWidth().clickable { tool.open(group, null) }.padding(16.dp, 12.dp, 4.dp, 4.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f).semantics { heading() }) {
                                Text(group.file.name, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleSmall)
                                val inside = listOf(group.entry, group.inner).filter { it.isNotEmpty() }.joinToString(" › ")
                                if (inside.isNotEmpty()) Text(inside, style = MaterialTheme.typography.bodySmall)
                                val folder = tool.folder?.let { group.file.parentFile!!.toRelativeString(it) }.orEmpty()
                                if (folder.isNotEmpty()) Text(folder, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                            }
                            IconButton({ model.tools.show(group.file) }) { Icon(Icons.Outlined.FolderOpen, stringResource(R.string.show_in_folder)) }
                        }
                    }
                    items(group.hits.size, { "g$n h$it" }, { "hit" }) { i -> Hit(group.hits[i]) { tool.open(group, group.hits[i]) } }
                    if (group.more > 0) item("g$n more", "more") { Summary(stringResource(R.string.seek_more, group.more)) }
                }
                if (tool.problems.isNotEmpty()) {
                    item("failed") { Text(stringResource(R.string.seek_failed, tool.problems.size), Modifier.padding(16.dp, 16.dp, 16.dp, 4.dp).semantics { heading() }, style = MaterialTheme.typography.titleSmall) }
                    items(tool.problems) { problem ->
                        val reason = when (problem.reason) { "locked" -> R.string.seek_locked; "damaged" -> R.string.seek_damaged; "unsupported" -> R.string.seek_unsupported; "deep" -> R.string.seek_deep; "big" -> R.string.seek_big; else -> R.string.seek_unreadable }
                        Summary(listOf(problem.path.substringAfterLast('/'), problem.entry, problem.inner).filter { it.isNotEmpty() }.joinToString(" › ") + " · " + stringResource(reason))
                    }
                }
            }
        }
    }
}

@Composable
private fun Hit(hit: Grep.Hit, open: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().clickable(onClick = open).heightIn(min = 48.dp).padding(16.dp, 6.dp), Arrangement.Center) {
        Text(buildAnnotatedString {
            append(hit.text.take(hit.start))
            withStyle(SpanStyle(background = colors.tertiaryContainer, color = colors.onTertiaryContainer, fontWeight = FontWeight.Medium)) { append(hit.text.substring(hit.start, hit.start + hit.length)) }
            append(hit.text.drop(hit.start + hit.length))
        }, style = MaterialTheme.typography.bodyMedium)
        Text(where(hit.place), color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
internal fun LogScreen(model: ArchiverModel, tool: Tools.LogView, snackbar: @Composable () -> Unit) {
    var changes by rememberSaveable { mutableStateOf(true) }
    Scaffold(topBar = { Bar(tool.file.name, model.tools::back) { Tool(Icons.Outlined.Description, stringResource(R.string.open)) { model.showing.look(tool.file, listOf(tool.file)) } } }, snackbarHost = snackbar) { padding ->
        LazyColumn(Modifier.padding(padding).fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
            val found = tool.found
            if (found == null) { item { LinearProgressIndicator({ tool.percent / 100f }, Modifier.fillMaxWidth()) }; return@LazyColumn }
            item {
                Column {
                    Summary(stringResource(R.string.log_lines, found.now.lines))
                    if (found.now.first.isNotEmpty()) Summary(stringResource(R.string.log_time, found.now.first, found.now.last))
                    if (found.now.levels.isNotEmpty()) Summary(found.now.levels.entries.joinToString("   ") { (level, count) -> "$level $count" + (found.old.levels[level]?.let { " ($it)" } ?: "") })
                    tool.old?.let { Summary(stringResource(R.string.log_old, it.name)) }
                    if (found.now.full || found.old.full) Summary(stringResource(R.string.log_full))
                    if (tool.old != null) Row(Modifier.padding(horizontal = 16.dp)) { FilterChip(changes, { changes = !changes }, { Text(stringResource(R.string.log_changes)) }) }
                    Text(stringResource(if (found.groups.isEmpty()) R.string.log_none else R.string.log_errors), Modifier.padding(16.dp, 12.dp, 16.dp, 4.dp).semantics { heading() }, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleSmall)
                }
            }
            val groups = if (tool.old == null || !changes) found.groups else found.groups.filter { it.mark != "same" }.sortedBy { listOf("new", "more", "fewer", "gone").indexOf(it.mark) }
            items(groups) { group -> Group(group) {
                val file = if (group.mark == "gone") tool.old!! else tool.file
                // The part of a line that is the same each time is what can be found again.
                model.showing.goal = ArchiverModel.Goal(file, group.example.trim().take(60), group.first.toInt())
                model.showing.look(file, listOf(file))
            } }
        }
    }
}

@Composable
private fun Group(group: LogSummary.Group, open: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().clickable(onClick = open).padding(16.dp, 8.dp)) {
        val mark = when (group.mark) { "new" -> R.string.log_new; "gone" -> R.string.log_gone; "more" -> R.string.log_more; "fewer" -> R.string.log_fewer; "same" -> R.string.log_same; else -> null }
        val count = if (group.mark == "gone") stringResource(R.string.log_before, group.before ?: 0) else stringResource(R.string.log_times, group.count) + (group.before?.takeIf { it > 0 }?.let { ", " + stringResource(R.string.log_before, it) } ?: "")
        Text(listOfNotNull(mark?.let { stringResource(it) }, group.level, count).joinToString(" · "), color = if (group.level == "WARN") colors.onSurfaceVariant else colors.error, style = MaterialTheme.typography.labelMedium)
        Text(group.message, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall, maxLines = 4)
        Text(if (group.first == group.last) stringResource(R.string.log_one, group.first) else stringResource(R.string.log_where, group.first, group.last), color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
    }
}
