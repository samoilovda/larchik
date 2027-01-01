@file:OptIn(ExperimentalMaterial3Api::class)

package icu.samoilov.archiver.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import icu.samoilov.archiver.ArchiverModel
import icu.samoilov.archiver.Look
import icu.samoilov.archiver.R
import icu.samoilov.archiver.Tidy
import icu.samoilov.archiver.Tools
import icu.samoilov.archiver.Xray

@Composable
internal fun LookScreen(model: ArchiverModel, tool: Tools.LookView, snackbar: @Composable () -> Unit) {
    val context = LocalContext.current
    Scaffold(topBar = { Bar(stringResource(R.string.xray), model.tools::back) }, snackbarHost = snackbar) { padding ->
        LazyColumn(Modifier.padding(padding).fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
            item {
                Column(Modifier.padding(16.dp, 0.dp, 16.dp, 8.dp)) {
                    Text(tool.file.name, style = MaterialTheme.typography.titleMedium)
                    Text(size(context, tool.size), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            val report = tool.report
            if (report == null) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            else {
                item { Fact(Look.Row(stringResource(R.string.xray_kind), when (report.kind) {
                    Xray.Kind.Unknown -> stringResource(if (report.sealed) R.string.xray_sealed else R.string.xray_unknown)
                    Xray.Kind.Text -> stringResource(R.string.xray_text)
                    Xray.Kind.Exe -> stringResource(R.string.kind_windows)
                    Xray.Kind.Elf -> stringResource(R.string.kind_linux)
                    Xray.Kind.Dex -> stringResource(R.string.kind_dex)
                    Xray.Kind.Script -> stringResource(R.string.kind_script)
                    Xray.Kind.Ttf -> stringResource(R.string.kind_font)
                    Xray.Kind.Apps -> stringResource(R.string.kind_apps)
                    else -> report.kind.label
                })) { model.tools.copy(it) } }
                items(report.rows) { row -> Fact(row) { model.tools.copy(it) } }
                if (report.entropy.isNotEmpty()) item { Entropy(report.entropy, report.kind == Xray.Kind.Unknown) }
            }
            item { Text(stringResource(R.string.xray_sums), Modifier.padding(16.dp, 16.dp, 16.dp, 4.dp).semantics { heading() }, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleSmall) }
            val sums = tool.sums
            if (sums != null) items(sums) { (name, sum) -> Fact(Look.Row(name, sum)) { model.tools.copy(it) } }
            else item {
                val progress = tool.counted
                if (progress == null) TextButton({ model.tools.count(tool) }, Modifier.padding(horizontal = 8.dp)) { Text(stringResource(R.string.xray_count)) }
                else LinearProgressIndicator({ progress }, Modifier.fillMaxWidth().padding(16.dp))
            }
        }
    }
}

@Composable
private fun Fact(row: Look.Row, copy: (String) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val label = stringResource(R.string.copy)
    Row(Modifier.fillMaxWidth().clickable(onClickLabel = label) { copy(row.text) }.heightIn(min = 48.dp).padding(16.dp, 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(row.name, color = if (row.warn) colors.error else colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            val sum = row.text.length >= 32 && row.text.all { it in '0'..'9' || it in 'a'..'f' }
            Text(row.text, fontFamily = if (sum) FontFamily.Monospace else null, style = if (sum) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyLarge)
        }
        if (row.warn) Icon(Icons.Outlined.WarningAmber, null, Modifier.padding(start = 8.dp), colors.error)
    }
}

/** Plain text stays low, what is packed or locked reaches the top. */
@Composable
private fun Entropy(parts: FloatArray, strange: Boolean) = Column(Modifier.padding(16.dp, 8.dp)) {
    val average = parts.average()
    val text = stringResource(R.string.xray_entropy_value, "%.1f".format(average))
    Text(stringResource(R.string.xray_entropy), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
    val bar = MaterialTheme.colorScheme.primary
    val line = MaterialTheme.colorScheme.outlineVariant
    Canvas(Modifier.fillMaxWidth().height(64.dp).padding(vertical = 4.dp).semantics { contentDescription = text }) {
        val step = size.width / parts.size
        for (i in parts.indices) { val high = size.height * parts[i] / 8; drawRect(bar, Offset(i * step, size.height - high), Size(step * .8f, high)) }
        drawLine(line, Offset(0f, 0f), Offset(size.width, 0f), 1.dp.toPx())
    }
    Text(text + " · " + stringResource(if (average > 7.5 && strange) R.string.xray_dense else if (average > 7.5) R.string.xray_packed else if (average > 5.5) R.string.xray_mixed else R.string.xray_loose), style = MaterialTheme.typography.bodySmall)
}

@Composable
internal fun TidyScreen(model: ArchiverModel, tool: Tools.TidyView, snackbar: @Composable () -> Unit) {
    val context = LocalContext.current
    val tools = model.tools
    Scaffold(
        topBar = { Bar(stringResource(R.string.tidy), tools::back) { if (tool.running) TextButton({ tools.stopTidy(tool) }) { Text(stringResource(R.string.stop_search)) } } },
        bottomBar = {
            if (tool.marked.isNotEmpty() || tool.thrown.isNotEmpty()) Bottom {
                if (tool.marked.isNotEmpty()) Button({ tools.throwTidy(tool) }, Modifier.fillMaxWidth(), enabled = !tool.running) { Text(stringResource(R.string.tidy_throw, size(context, tool.freed))) }
                else Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.in_trash, tool.thrown.size), Modifier.weight(1f))
                    TextButton({ tools.undoTidy(tool) }) { Text(stringResource(R.string.bring_back)) }
                }
            }
        },
        snackbarHost = snackbar,
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            Text(place(tool.folder), Modifier.padding(16.dp, 0.dp, 16.dp, 8.dp), style = MaterialTheme.typography.titleMedium)
            if (tool.running) { LinearProgressIndicator(Modifier.fillMaxWidth()); Summary(tool.now.orEmpty()) }
            LazyColumn(Modifier.fillMaxSize()) {
                if (!tool.running && tool.finds.isEmpty()) item("none") { Text(stringResource(R.string.tidy_none), Modifier.padding(16.dp)) }
                for (why in Tidy.Why.entries) {
                    val finds = tool.finds.filter { it.why == why }.sortedByDescending { it.size }
                    if (finds.isEmpty()) continue
                    item("head $why", "head") {
                        Column(Modifier.padding(16.dp, 16.dp, 16.dp, 4.dp)) {
                            Text(stringResource(when (why) { Tidy.Why.Unpacked -> R.string.tidy_unpacked; Tidy.Why.App -> R.string.tidy_apps; Tidy.Why.Parts -> R.string.tidy_parts; Tidy.Why.Unfinished -> R.string.tidy_unfinished }) + " · " + size(context, finds.sumOf { it.size }),
                                Modifier.semantics { heading() }, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleSmall)
                            Text(stringResource(when (why) { Tidy.Why.Unpacked -> R.string.tidy_unpacked_text; Tidy.Why.App -> R.string.tidy_apps_text; Tidy.Why.Parts -> R.string.tidy_parts_text; Tidy.Why.Unfinished -> R.string.tidy_unfinished_text }), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    items(finds, key = { it.key.path }, contentType = { 0 }) { find ->
                        val about = when (why) {
                            Tidy.Why.Unpacked -> if (find.about.isEmpty()) stringResource(R.string.tidy_beside) else stringResource(R.string.tidy_in, find.about)
                            Tidy.Why.App -> stringResource(R.string.tidy_installed, find.about)
                            Tidy.Why.Parts -> stringResource(R.string.tidy_missing, find.about)
                            Tidy.Why.Unfinished -> find.key.parentFile!!.toRelativeString(tool.folder)
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.weight(1f)) {
                                FileRow(find.key.name, false, about, size = size(context, find.size), picked = find in tool.marked, onPick = { tools.markTidy(tool, find) }) { tools.markTidy(tool, find) }
                            }
                            IconButton({ tools.show(find.key) }) { Icon(Icons.Outlined.FolderOpen, stringResource(R.string.show_in_folder)) }
                        }
                    }
                }
                if (!tool.running) item("twins") { TextButton({ tools.twins(tool.folder) }, Modifier.padding(8.dp)) { Text(stringResource(R.string.twins_find)) } }
            }
        }
    }
}
