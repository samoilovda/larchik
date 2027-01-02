package icu.samoilov.archiver.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.rememberScrollableState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.scrollableArea
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ScrollAxisRange
import androidx.compose.ui.semantics.horizontalScrollAxisRange
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import icu.samoilov.archiver.ArchiverModel
import icu.samoilov.archiver.Preview
import icu.samoilov.archiver.R
import icu.samoilov.archiver.Table
import icu.samoilov.archiver.cells
import icu.samoilov.archiver.columnEdges
import icu.samoilov.archiver.numeric
import icu.samoilov.archiver.visibleColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

@Composable
internal fun PageScreen(model: ArchiverModel, page: ArchiverModel.Page, snackbar: @Composable () -> Unit) {
    val name = page.item.name
    val csv = Preview.isTable(name)
    var table by rememberSaveable(page.file) { mutableStateOf(csv) }
    var separator by rememberSaveable(page.file) { mutableStateOf<Char?>(null) }
    val goal = remember(page.file) { model.showing.goal?.takeIf { it.file == page.file }.also { model.showing.goal = null } }
    var query by rememberSaveable(page.file) { mutableStateOf(goal?.term) }
    var line by rememberSaveable(page.file) { mutableStateOf(goal?.line) }
    var index by rememberSaveable(page.file) { mutableIntStateOf(0) }
    val text = page.text
    val matches by key(text, query) { produceState<List<IntRange>>(emptyList()) {
        val term = query ?: return@produceState
        value = Table.find(text.whole, term)
    } }
    LaunchedEffect(matches) {
        val wanted = line ?: return@LaunchedEffect
        if (matches.isEmpty()) return@LaunchedEffect
        line = null
        // Counted once, up to the line: the text may be long and the matches many.
        val whole = text.whole
        val start = withContext(Dispatchers.Default) { var at = 0; repeat(wanted - 1) { at = whole.indexOf('\n', at).let { n -> if (n < 0) return@repeat else n + 1 } }; at }
        index = matches.indexOfFirst { it.first >= start }.coerceAtLeast(0)
    }
    val focus = remember { FocusRequester() }
    fun find() {
        table = false
        if (query == null) query = "" else focus.requestFocus()
    }
    fun move(by: Int) {
        if (matches.isNotEmpty()) index = (index + by + matches.size) % matches.size
    }
    val keys = LocalKeys.current
    SideEffect {
        keys.findingText = query != null
        keys.text = {
            when (it) {
                Command.Find -> find()
                Command.Escape -> if (query != null) query = null else model.back()
                Command.NextMatch -> move(1)
                Command.PreviousMatch -> move(-1)
                else -> Unit
            }
        }
    }
    DisposableEffect(keys) { onDispose { keys.text = null; keys.findingText = false } }
    BackHandler(query != null) { query = null }
    Scaffold(
        modifier = Modifier.imePadding(),
        topBar = {
            if (query != null) {
                LaunchedEffect(Unit) { if (goal == null) focus.requestFocus() }
                Row(Modifier.statusBarsPadding().fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Tool(Icons.Outlined.Close, stringResource(R.string.stop_finding)) { query = null }
                    OutlinedTextField(query.orEmpty(), { query = it; index = 0 }, Modifier.weight(1f).focusRequester(focus),
                        singleLine = true, label = { Text(stringResource(R.string.text_find), maxLines = 1) },
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = { move(1) }))
                    Tool(Icons.Outlined.KeyboardArrowUp, stringResource(R.string.prev_match)) { move(-1) }
                    Tool(Icons.Outlined.KeyboardArrowDown, stringResource(R.string.next_match)) { move(1) }
                }
                LaunchedEffect(matches.size) { if (matches.isNotEmpty() && index >= matches.size) index = 0 }
            } else Bar(name, { model.back() }) {
                Tool(Icons.Outlined.Search, stringResource(R.string.text_find)) { find() }
                Actions(model, page.item) {
                    if (csv) item(if (table) R.string.as_text else R.string.as_table, Icons.Outlined.TableChart) { table = !table }
                    if (!table) DropdownMenuItem({ Text(stringResource(R.string.wrap)) }, { model.showing.wrapLines(!model.showing.wrap) },
                        Modifier.semantics { selected = model.showing.wrap }, leadingIcon = { Checkbox(model.showing.wrap, null) })
                    if (page.whole) {
                        item(R.string.copy_text, Icons.Outlined.ContentCopy) { model.showing.copyText() }
                        if (!csv && text.old) item(R.string.save_utf8, Icons.Outlined.Translate, model.showing::saveUtf8)
                    }
                }
            }
        },
        snackbarHost = snackbar,
    ) { padding ->
        val context = LocalContext.current
        Column(Modifier.padding(padding).fillMaxSize()) {
            if (query != null) Text(stringResource(R.string.one_of, if (matches.isEmpty()) 0 else index + 1, matches.size),
                Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodySmall)
            else {
                text.encoding?.let { Encodings(it, text.samples, R.string.text_in, R.string.text_title, model.showing::readAs) }
                if (!page.whole) Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
                    FilterChip(!page.end, { if (page.end) model.showing.readFrom(false) }, { Text(stringResource(R.string.text_start)) })
                    FilterChip(page.end, { if (!page.end) model.showing.readFrom(true) }, { Text(stringResource(R.string.text_end)) })
                    Text(stringResource(R.string.text_part, size(context, page.bytes.size.toLong()), size(context, page.size)), style = MaterialTheme.typography.bodySmall)
                }
            }
            if (table) Sheet(model, text, separator, { separator = it }) { table = false }
            else key(page.file, page.end) { Lines(text, matches, index, model.showing.wrap, Preview.hasColumns(name)) }
        }
    }
}

@Composable
private fun Lines(text: Preview.Text, matches: List<IntRange>, index: Int, wrap: Boolean, columns: Boolean) {
    val style = LocalTextStyle.current.let { if (!wrap || columns) it.copy(fontFamily = FontFamily.Monospace) else it }
    val list = rememberLazyListState()
    val scroll = rememberScrollState()
    val measurer = rememberTextMeasurer()
    val rows = text.rows
    val hit = matches.getOrNull(index)
    val colors = MaterialTheme.colorScheme
    val normal = SpanStyle(background = colors.tertiaryContainer, color = colors.onTertiaryContainer)
    val current = SpanStyle(background = colors.primary, color = colors.onPrimary)
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val room = constraints.maxWidth - with(LocalDensity.current) { 32.dp.roundToPx() }
        LaunchedEffect(hit, wrap, room, text) {
            if (hit == null || room <= 0) return@LaunchedEffect
            val row = text.rowAt(hit.first)
            val line = measurer.measure(rows[row], style, softWrap = wrap, constraints = if (wrap) Constraints(maxWidth = room) else Constraints())
            val box = line.getCursorRect(hit.first - text.offsets[row])
            list.scrollToItem(row, box.top.toInt())
            if (!wrap) scroll.scrollTo((box.left.toInt() - room / 3).coerceAtLeast(0))
        }
        val width = if (wrap) maxWidth else {
            val pixels = remember(text, style) { measurer.measure(rows.maxBy { it.length }, style, softWrap = false).size.width }
            maxOf(maxWidth, with(LocalDensity.current) { pixels.toDp() } + 40.dp)
        }
        SelectionContainer {
            Box(if (wrap) Modifier else Modifier.horizontalScroll(scroll)) {
                LazyColumn(Modifier.fillMaxHeight().width(width), list, contentPadding = PaddingValues(16.dp, 8.dp)) {
                    items(rows.size) { row ->
                        val start = text.offsets[row]
                        val content = rows[row]
                        val marked = remember(text, row, matches, hit, normal, current) {
                            buildAnnotatedString {
                                append(content)
                                val first = matches.binarySearchBy(start) { it.last }.let { if (it < 0) -it - 1 else it }
                                for (i in first until matches.size) {
                                    val range = matches[i]
                                    if (range.first >= start + content.length) break
                                    addStyle(normal, maxOf(0, range.first - start), minOf(content.length, range.last - start + 1))
                                }
                                if (hit != null && hit.last >= start && hit.first < start + content.length)
                                    addStyle(current, maxOf(0, hit.first - start), minOf(content.length, hit.last - start + 1))
                            }
                        }
                        Text(marked, style = style, softWrap = wrap)
                    }
                }
            }
        }
    }
}

@Composable
private fun Sheet(model: ArchiverModel, text: Preview.Text, separator: Char?, choose: (Char) -> Unit, asText: () -> Unit) {
    val table = remember(text, separator) { if (separator == null) Table(text.whole) else Table(text.whole, separator) }
    val data by key(table) { produceState<Pair<List<List<String>>, IntArray>?>(null) {
        try { value = withContext(Dispatchers.Default) { table.cells() } }
        catch (e: OutOfMemoryError) { asText(); model.error = model.describe(e) }
    } }
    var menu by remember { mutableStateOf(false) }
    val marks = mapOf(',' to R.string.comma_mark, ';' to R.string.semicolon_mark, '\t' to R.string.tab_mark, '|' to R.string.bar_mark)
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
        Box {
            TextButton({ menu = true }) {
                Text(stringResource(R.string.separator) + " · " + stringResource(marks.getValue(table.separator)))
                Icon(Icons.Outlined.ArrowDropDown, null)
            }
            DropdownMenu(menu, { menu = false }) {
                for ((mark, label) in marks) DropdownMenuItem({ Text(stringResource(label)) }, { menu = false; choose(mark) })
            }
        }
        TextButton(asText) { Text(stringResource(R.string.as_text)) }
    }
    if (data == null) { LinearProgressIndicator(Modifier.fillMaxWidth()); return }
    val (rows, sample) = data!!
    key(table) { Cells(model, rows.size, sample, rememberLazyListState()) { rows[it] } }
}

@Composable
internal fun Cells(model: ArchiverModel, count: Int, sample: IntArray, list: LazyListState,
    row: (Int) -> List<String>?) {
    var cell by remember { mutableStateOf<String?>(null) }
    val density = LocalDensity.current
    val pixels by produceState<IntArray?>(null, sample, density) {
        value = withContext(Dispatchers.Default) {
            with(density) { columnEdges(sample) { ((it * 9 + 8).sp.toDp().coerceAtMost(260.dp) + 24.dp).roundToPx() } }
        }
    }
    val edges = pixels ?: return
    var offset by rememberSaveable { mutableDoubleStateOf(0.0) }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val room = constraints.maxWidth
        val limit = (edges.last() - room).coerceAtLeast(0)
        fun left() = offset.roundToInt().coerceAtMost(limit)
        val scroll = rememberScrollableState { delta ->
            val start = offset.coerceAtMost(limit.toDouble())
            offset = (start + delta).coerceIn(0.0, limit.toDouble())
            (offset - start).toFloat()
        }
        val visible by remember(edges, room) { derivedStateOf(structuralEqualityPolicy()) {
            visibleColumns(edges, left(), room)
        } }
        val draw = @Composable { row: List<String>, head: Boolean ->
            val columns = visible
            val colors = MaterialTheme.colorScheme
            // Only the two partially visible cells can extend beyond the viewport.
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).background(if (head) colors.surfaceContainerHigh else colors.surface)
                .wrapContentWidth(Alignment.Start, unbounded = true).offset { IntOffset(edges[columns.first] - left(), 0) }) {
                for (i in columns) {
                    val value = row.getOrNull(i).orEmpty()
                    val width = with(density) { (edges[i + 1] - edges[i]).toDp() }
                    Text(value.take(256), Modifier.width(width).clickable { cell = value }.heightIn(min = 48.dp)
                        .wrapContentHeight().padding(horizontal = 12.dp), maxLines = 1, overflow = TextOverflow.Ellipsis,
                        style = if (head) MaterialTheme.typography.titleSmall else MaterialTheme.typography.bodyMedium,
                        textAlign = if (value.numeric()) TextAlign.End else TextAlign.Start)
                }
            }
            HorizontalDivider()
        }
        Box(Modifier.scrollableArea(scroll, Orientation.Horizontal, enabled = limit > 0).semantics {
            horizontalScrollAxisRange = ScrollAxisRange({ left().toFloat() }, { limit.toFloat() })
        }) {
            LazyColumn(Modifier.fillMaxSize(), list) {
                if (count > 0) {
                    stickyHeader { draw(row(0).orEmpty(), true) }
                    items(count - 1) {
                        val cells = row(it + 1)
                        if (cells != null) draw(cells, false)
                        else Box(Modifier.height(49.dp)) { LinearProgressIndicator() }
                    }
                }
            }
        }
    }
    cell?.let { value ->
        AlertDialog(
            onDismissRequest = { cell = null },
            text = { SelectionContainer { Text(value, Modifier.verticalScroll(rememberScrollState())) } },
            confirmButton = { TextButton({ model.showing.copyText(value); cell = null }) { Text(stringResource(R.string.copy)) } },
            dismissButton = { TextButton({ cell = null }) { Text(stringResource(R.string.ok)) } },
        )
    }
}
