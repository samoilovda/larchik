package icu.samoilov.archiver.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import icu.samoilov.archiver.ArchiverModel
import icu.samoilov.archiver.Preview
import icu.samoilov.archiver.R
import icu.samoilov.archiver.Table
import icu.samoilov.archiver.cells
import icu.samoilov.archiver.numeric
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun PageScreen(model: ArchiverModel, page: ArchiverModel.Page, snackbar: @Composable () -> Unit) {
    val name = page.item.name
    val csv = Preview.isTable(name)
    var table by rememberSaveable(page.file) { mutableStateOf(csv) }
    var separator by rememberSaveable(page.file) { mutableStateOf<Char?>(null) }
    var query by rememberSaveable(page.file) { mutableStateOf<String?>(null) }
    var index by rememberSaveable(page.file) { mutableIntStateOf(0) }
    val text = page.text
    val matches by key(text, query) { produceState<List<IntRange>>(emptyList()) {
        val term = query ?: return@produceState
        value = Table.find(text.whole, term)
    } }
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
                LaunchedEffect(Unit) { focus.requestFocus() }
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
                    if (!table) DropdownMenuItem({ Text(stringResource(R.string.wrap)) }, { model.wrapLines(!model.wrap) },
                        Modifier.semantics { selected = model.wrap }, leadingIcon = { Checkbox(model.wrap, null) })
                    if (page.whole) {
                        item(R.string.copy_text, Icons.Outlined.ContentCopy) { model.copyText() }
                        if (!csv && text.old) item(R.string.save_utf8, Icons.Outlined.Translate, model::saveUtf8)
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
                text.encoding?.let { Encodings(it, text.samples, R.string.text_in, R.string.text_title, model::readAs) }
                if (!page.whole) Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
                    FilterChip(!page.end, { if (page.end) model.readFrom(false) }, { Text(stringResource(R.string.text_start)) })
                    FilterChip(page.end, { if (!page.end) model.readFrom(true) }, { Text(stringResource(R.string.text_end)) })
                    Text(stringResource(R.string.text_part, size(context, page.bytes.size.toLong()), size(context, page.size)), style = MaterialTheme.typography.bodySmall)
                }
            }
            if (table) Sheet(model, text, separator, { separator = it }) { table = false }
            else key(page.file, page.end) { Lines(text, matches, index, model.wrap, Preview.hasColumns(name)) }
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
    val widths = remember(sample, density) { with(density) { sample.map { (it * 9).sp.toDp().coerceAtMost(260.dp) + 24.dp } } }
    val edges = remember(widths, density) { widths.runningFold(0) { sum, w -> sum + with(density) { w.roundToPx() } } }
    val scroll = rememberScrollState()
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val room = constraints.maxWidth
        val visible by remember(scroll, edges, room) { derivedStateOf(structuralEqualityPolicy()) {
            fun at(x: Int) = edges.binarySearch(x).let { if (it >= 0) it else -it - 2 }
            at(scroll.value)..minOf(widths.lastIndex, at(scroll.value + room))
        } }
        val width = maxOf(maxWidth, with(density) { edges.last().toDp() })
        val draw = @Composable { row: List<String>, head: Boolean ->
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).background(if (head) MaterialTheme.colorScheme.surfaceContainerHigh else MaterialTheme.colorScheme.surface)) {
                Spacer(Modifier.width(with(density) { edges[visible.first].toDp() }))
                for (i in visible) {
                    val value = row.getOrNull(i).orEmpty()
                    Text(value.take(256), Modifier.width(widths[i]).clickable { cell = value }.heightIn(min = 48.dp)
                        .wrapContentHeight().padding(horizontal = 12.dp), maxLines = 1, overflow = TextOverflow.Ellipsis,
                        style = if (head) MaterialTheme.typography.titleSmall else MaterialTheme.typography.bodyMedium,
                        textAlign = if (value.numeric()) TextAlign.End else TextAlign.Start)
                }
            }
            HorizontalDivider()
        }
        Box(Modifier.horizontalScroll(scroll)) {
            LazyColumn(Modifier.fillMaxHeight().width(width), list) {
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
            confirmButton = { TextButton({ model.copyText(value); cell = null }) { Text(stringResource(R.string.copy)) } },
            dismissButton = { TextButton({ cell = null }) { Text(stringResource(R.string.ok)) } },
        )
    }
}
