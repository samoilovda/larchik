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
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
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
import icu.samoilov.archiver.Texts
import icu.samoilov.archiver.Tools
import icu.samoilov.archiver.read.isTable
import kotlinx.coroutines.launch

/** How many lines that are the same stand around a change, and from how many on they are folded away. */
private const val AROUND = 2
private const val FOLD = 3

/** @property row null for lines folded away, [folded] of them from [run] on. @property first of its change. @property part of a long row */
internal class Shown(val row: Diff.Row?, val part: Int, val run: Int, val folded: Int, val first: Boolean)

/** @param open the runs that were unfolded. What is the same is folded inside a long row as well. */
internal fun shown(rows: List<Diff.Row>, open: Set<Int>): List<Shown> {
    val all = rows.flatMap { row -> row.parts.indices.map { row to it } }
    val same = BooleanArray(all.size) { i -> all[i].let { (row, part) -> row.parts[part].all { it.kind == Kind.Same } } }
    return buildList {
        var i = 0
        while (i < all.size) {
            if (!same[i]) { add(Shown(all[i].first, all[i].second, i, 0, i == 0 || same[i - 1])); i++; continue }
            var end = i
            while (end < all.size && same[end]) end++
            val from = if (i == 0) 0 else i + AROUND
            val to = if (end == all.size) end else end - AROUND
            val fold = to - from >= FOLD && i !in open
            for (at in i until end) {
                if (!fold || at < from || at >= to) add(Shown(all[at].first, all[at].second, i, 0, false))
                else if (at == from) add(Shown(null, 0, i, to - from, false))
            }
            i = end
        }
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
                    val texts = tool.texts
                    if (rows != null && texts != null) for ((file, text) in listOf(tool.old to texts.first, tool.new to texts.second)) {
                        if (text.lines.isEmpty()) Caution(stringResource(R.string.diff_empty, file.name))
                        if (text.broken) Caution(stringResource(R.string.diff_broken, file.name))
                        if (text.pending) Caution(stringResource(R.string.diff_pending, file.name))
                    }
                    val sure = texts != null && texts.toList().none { it.broken || it.lines.isEmpty() }
                    if (rows != null && (sure || changes.isNotEmpty())) Summary(if (changes.isEmpty()) stringResource(R.string.diff_none) else listOf(R.string.diff_changed to Kind.Changed, R.string.diff_gone to Kind.Gone, R.string.diff_added to Kind.New)
                        .mapNotNull { (label, kind) -> rows.count { it.kind == kind }.takeIf { it > 0 }?.let { stringResource(label) + ": " + it } }.joinToString("   "))
                    val names = listOf(tool.old.name, tool.new.name)
                    if (rows != null) listOfNotNull(R.string.diff_limits.takeIf { names.any { !Texts.plain(it) && !isTable(it) } }, R.string.diff_limits_table.takeIf { names.any(::isTable) })
                        .forEach { Text(stringResource(it), Modifier.padding(16.dp, 4.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall) }
                } }
                if (changes.isNotEmpty()) items(list, contentType = { it.row != null }) { item ->
                    if (item.row != null) Line(item.row, item.part, Preview.hasColumns(tool.new.name))
                    else TextButton({ open += item.run }, Modifier.fillMaxWidth()) { Text(pluralStringResource(R.plurals.diff_same, item.folded, item.folded)) }
                }
            } }
        }
    }
}

@Composable
private fun Caution(text: String) = Text(text, Modifier.padding(16.dp, 4.dp), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)

/** Two files of one name are told by their folders. */
@Composable
private fun named(file: java.io.File, other: java.io.File): String {
    val context = LocalContext.current
    val date by produceState("", file) { value = with(kotlinx.coroutines.Dispatchers.IO) { kotlinx.coroutines.withContext(this) { date(context, file.lastModified()) } } }
    return listOf(if (file.name == other.name) place(file.parentFile!!) + "/" + file.name else file.name, date).filter { it.isNotEmpty() }.joinToString(" · ")
}

@Composable
private fun Line(row: Diff.Row, part: Int, columns: Boolean) {
    val colors = MaterialTheme.colorScheme
    val label = when (row.kind) { Kind.Gone -> R.string.diff_gone; Kind.New -> R.string.diff_added; Kind.Changed -> R.string.diff_changed; Kind.Same -> null }?.let { stringResource(it) }
    val gone = SpanStyle(color = colors.onErrorContainer, background = colors.errorContainer, textDecoration = TextDecoration.LineThrough)
    val new = SpanStyle(color = colors.onTertiaryContainer, background = colors.tertiaryContainer, fontWeight = FontWeight.Bold)
    val pieces = row.parts[part]
    val text = remember(pieces, colors) { buildAnnotatedString {
        for (piece in pieces) when (piece.kind) {
            Kind.Gone -> withStyle(gone) { append(piece.text) }
            Kind.New -> withStyle(new) { append(piece.text) }
            else -> append(piece.text)
        }
    } }
    // Struck out or not, to the ear it is all the same: what went and what came is said first.
    val said = if (row.kind != Kind.Changed) label?.let { it + ": " + text.text } else listOfNotNull(label, *listOf(R.string.diff_gone to Kind.Gone, R.string.diff_added to Kind.New)
        .mapNotNull { (name, kind) -> pieces.filter { it.kind == kind }.joinToString(", ") { it.text.trim() }.ifEmpty { null }?.let { stringResource(name) + ": " + it } }.toTypedArray(),
        pieces.filter { it.kind != Kind.Gone }.joinToString("") { it.text }).joinToString(". ")
    val shade = when (row.kind) { Kind.Same -> Color.Transparent; else -> colors.surfaceContainer }
    Row(Modifier.fillMaxWidth().background(shade).then(if (said != null) Modifier.clearAndSetSemantics { contentDescription = said } else Modifier).padding(16.dp, 4.dp)) {
        Text(when (row.kind) { Kind.Same -> " "; Kind.Gone -> "−"; Kind.New -> "+"; Kind.Changed -> "~" }, Modifier.width(20.dp), color = colors.onSurfaceVariant, fontFamily = FontFamily.Monospace)
        Column {
            val where = listOfNotNull(row.old?.where, row.new?.where).filter { it.isNotEmpty() }.distinct().joinToString(" → ")
            if (where.isNotEmpty() && row.kind != Kind.Same && part == 0) Text(where, color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelSmall)
            Text(text, color = if (row.kind == Kind.Same) colors.onSurfaceVariant else colors.onSurface, fontFamily = if (columns) FontFamily.Monospace else null,
                style = if (columns) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyMedium)
        }
    }
}
