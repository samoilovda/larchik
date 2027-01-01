package icu.samoilov.archiver.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import icu.samoilov.archiver.ArchiverModel
import icu.samoilov.archiver.Diff
import icu.samoilov.archiver.Diff.Kind
import icu.samoilov.archiver.Preview
import icu.samoilov.archiver.R
import icu.samoilov.archiver.Tools
import kotlinx.coroutines.launch

/** How many lines that are the same stand around a change, and from how many on they are folded away. */
private const val AROUND = 2
private const val FOLD = 3

/** @property row null for lines folded away, [folded] of them. @property run where the lines around it begin. @property first of its change */
private class Shown(val row: Diff.Row?, val run: Int, val folded: Int, val first: Boolean)

private fun shown(rows: List<Diff.Row>, open: Set<Int>): List<Shown> = buildList {
    var i = 0
    while (i < rows.size) {
        if (rows[i].kind != Kind.Same) { add(Shown(rows[i], i, 0, i == 0 || rows[i - 1].kind == Kind.Same)); i++; continue }
        var end = i
        while (end < rows.size && rows[end].kind == Kind.Same) end++
        val from = if (i == 0) 0 else i + AROUND
        val to = if (end == rows.size) end else end - AROUND
        val fold = to - from >= FOLD && i !in open
        for (at in i until end) {
            if (!fold || at < from || at >= to) add(Shown(rows[at], i, 0, false))
            else if (at == from) add(Shown(null, i, to - from, false))
        }
        i = end
    }
}

@Composable
internal fun DiffScreen(model: ArchiverModel, tool: Tools.DiffView, snackbar: @Composable () -> Unit) {
    val rows = tool.rows
    val open = remember(tool) { mutableStateListOf<Int>() }
    val list = remember(rows, open.size) { rows?.let { shown(it, open.toSet()) }.orEmpty() }
    val changes = remember(list) { list.indices.filter { list[it].first } }
    val state = rememberLazyListState()
    val scope = rememberCoroutineScope()
    // The names stand above the lines as one item.
    val at by remember(changes) { derivedStateOf { changes.indexOfLast { it + 1 <= state.firstVisibleItemIndex + if (state.firstVisibleItemScrollOffset > 0) 1 else 0 } } }
    var now by remember(tool) { mutableIntStateOf(-1) }
    fun go(step: Int) {
        // At the very end the list cannot bring the last changes to the top: the count goes on from the one shown last.
        val from = if (state.canScrollForward) at else maxOf(at, now)
        now = (from + step).coerceIn(0, changes.lastIndex)
        scope.launch { state.scrollToItem(changes[now] + 1) }
    }
    Scaffold(
        topBar = { Bar(stringResource(R.string.diff), model.tools::back) {
            if (rows != null) Tool(Icons.Outlined.SwapVert, stringResource(R.string.swap_panels)) { model.tools.turn(tool) }
        } },
        bottomBar = { if (changes.size > 1) Bottom {
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                val place = if (state.canScrollForward) at else maxOf(at, now)
                Text(stringResource(R.string.diff_at, (place + 1).coerceAtLeast(1), changes.size), Modifier.weight(1f))
                Tool(Icons.Outlined.KeyboardArrowUp, stringResource(R.string.diff_previous)) { go(-1) }
                Tool(Icons.Outlined.KeyboardArrowDown, stringResource(R.string.diff_next)) { go(1) }
            }
        } },
        snackbarHost = snackbar,
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            if (rows == null) LinearProgressIndicator(Modifier.fillMaxWidth())
            SelectionContainer { LazyColumn(Modifier.fillMaxSize(), state, contentPadding = PaddingValues(bottom = 24.dp)) {
                item(contentType = "names") { Column(Modifier.padding(vertical = 8.dp)) {
                    Summary(stringResource(R.string.diff_old, named(tool.old, tool.new)))
                    Summary(stringResource(R.string.diff_new, named(tool.new, tool.old)))
                    if (rows != null) Summary(if (changes.isEmpty()) stringResource(R.string.diff_none) else listOf(R.string.diff_changed to Kind.Changed, R.string.diff_gone to Kind.Gone, R.string.diff_added to Kind.New)
                        .mapNotNull { (label, kind) -> rows.count { it.kind == kind }.takeIf { it > 0 }?.let { stringResource(label) + ": " + it } }.joinToString("   "))
                } }
                if (changes.isNotEmpty()) items(list, contentType = { it.row != null }) { item ->
                    if (item.row != null) Line(item.row, Preview.hasColumns(tool.new.name))
                    else TextButton({ open += item.run }, Modifier.fillMaxWidth()) { Text(pluralStringResource(R.plurals.diff_same, item.folded, item.folded)) }
                }
            } }
        }
    }
}

/** Two files of one name are told by their folders. */
@Composable
private fun named(file: java.io.File, other: java.io.File): String {
    val context = LocalContext.current
    val date by produceState("", file) { value = with(kotlinx.coroutines.Dispatchers.IO) { kotlinx.coroutines.withContext(this) { date(context, file.lastModified()) } } }
    return listOf(if (file.name == other.name) place(file.parentFile!!) + "/" + file.name else file.name, date).filter { it.isNotEmpty() }.joinToString(" · ")
}

@Composable
private fun Line(row: Diff.Row, columns: Boolean) {
    val colors = MaterialTheme.colorScheme
    val label = when (row.kind) { Kind.Gone -> R.string.diff_gone; Kind.New -> R.string.diff_added; Kind.Changed -> R.string.diff_changed; Kind.Same -> null }?.let { stringResource(it) }
    val gone = SpanStyle(color = colors.onErrorContainer, background = colors.errorContainer, textDecoration = TextDecoration.LineThrough)
    val new = SpanStyle(color = colors.onTertiaryContainer, background = colors.tertiaryContainer, fontWeight = FontWeight.Bold)
    val text = remember(row, colors) { buildAnnotatedString {
        when (row.kind) {
            Kind.Same -> append(row.new!!.text)
            Kind.Gone -> withStyle(gone) { append(row.old!!.text) }
            Kind.New -> withStyle(new) { append(row.new!!.text) }
            Kind.Changed -> for (piece in row.pieces) when (piece.kind) {
                Kind.Gone -> withStyle(gone) { append(piece.text) }
                Kind.New -> withStyle(new) { append(piece.text) }
                else -> append(piece.text)
            }
        }
    } }
    val said = if (row.kind == Kind.Changed) label + ". " + stringResource(R.string.diff_old, row.old!!.text) + ". " + stringResource(R.string.diff_new, row.new!!.text) else label?.let { it + ": " + text.text }
    val shade = when (row.kind) { Kind.Same -> Color.Transparent; else -> colors.surfaceContainer }
    Row(Modifier.fillMaxWidth().background(shade).semantics { if (said != null) contentDescription = said }.padding(16.dp, 4.dp)) {
        Text(when (row.kind) { Kind.Same -> " "; Kind.Gone -> "−"; Kind.New -> "+"; Kind.Changed -> "~" }, Modifier.width(20.dp), color = colors.onSurfaceVariant, fontFamily = FontFamily.Monospace)
        Column {
            val where = listOfNotNull(row.old?.where, row.new?.where).filter { it.isNotEmpty() }.distinct().joinToString(" → ")
            if (where.isNotEmpty() && row.kind != Kind.Same) Text(where, color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelSmall)
            Text(text, color = if (row.kind == Kind.Same) colors.onSurfaceVariant else colors.onSurface, fontFamily = if (columns) FontFamily.Monospace else null,
                style = if (columns) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyMedium)
        }
    }
}
