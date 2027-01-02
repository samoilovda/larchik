package icu.samoilov.archiver.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import icu.samoilov.archiver.ArchiverModel
import icu.samoilov.archiver.Compare
import icu.samoilov.archiver.Comparison
import icu.samoilov.archiver.R
import icu.samoilov.archiver.canTake
import icu.samoilov.archiver.reversed
import icu.samoilov.archiver.takeChecked
import icu.samoilov.archiver.Compare.Verdict
import icu.samoilov.archiver.Sums.State
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val Verdict.label get() = when (this) {
    Verdict.OnlyLeft -> R.string.only_left
    Verdict.OnlyRight -> R.string.only_right
    Verdict.Different -> R.string.different
    Verdict.Same -> R.string.identical
    Verdict.Unsure -> R.string.unsure
}

@Composable
private fun facts(item: Compare.Item?): String {
    if (item == null) return "—"
    val context = LocalContext.current
    val size = if (item.folder) stringResource(R.string.directory) else item.size?.let { size(context, it) } ?: "—"
    return listOfNotNull(size, item.date ?: item.modified?.let { date(context, it) }).joinToString(" · ")
}

@Composable
internal fun CompareScreen(model: ArchiverModel, compare: Comparison, snackbar: @Composable () -> Unit) {
    val done = compare.result
    val swap = compare.swapped
    val from = compare.from
    val to = compare.to
    val scope = rememberCoroutineScope()
    val filters = compare.filters
    val unchecked = compare.unchecked
    val active = Verdict.entries.filter { filters[it] ?: (it != Verdict.Same) }
    val result by key(done, swap) { produceState<Compare.Result?>(null) {
        if (done != null) value = if (!swap) done else withContext(Dispatchers.Default) {
            Compare.Result(done.rows.map { ensureActive(); it.reversed() })
        }
    } }
    val visible by key(result, active) { produceState<List<Compare.Row>?>(null) {
        result?.let { value = withContext(Dispatchers.Default) { it.rows.filter { row -> ensureActive(); row.verdict in active } } }
    } }
    val rows = visible.orEmpty()
    val counts = result?.counts.orEmpty()
    fun count(v: Verdict) = counts[v] ?: 0
    var detail by remember { mutableStateOf<Compare.Row?>(null) }
    val canCopy = to.open == null
    val picked by key(visible, unchecked.size) { produceState(0) {
        val skipped = unchecked.toMap()
        value = withContext(Dispatchers.Default) { rows.count { ensureActive(); it.canTake && it.left!!.path !in skipped } }
    } }
    Scaffold(
        topBar = { Bar(stringResource(R.string.compare_panels), { model.back() }) {
            if (done != null) Tool(Icons.Outlined.SwapHoriz, stringResource(R.string.swap_panels)) { compare.swap() }
        } },
        bottomBar = {
            if (done != null) Bottom {
                if (!canCopy) Text(stringResource(R.string.archive_target), style = MaterialTheme.typography.bodySmall)
                else {
                    if (count(Verdict.Different) > 0) Text(stringResource(R.string.take_note), style = MaterialTheme.typography.bodySmall)
                    Button({
                        val skipped = unchecked.toMap()
                        scope.launch {
                            val chosen = withContext(Dispatchers.Default) { rows.filter { ensureActive(); it.canTake && it.left!!.path !in skipped } }
                            if (swap == compare.swapped && visible === rows) model.takeChecked(compare, chosen)
                        }
                    }, Modifier.fillMaxWidth(), enabled = picked > 0) { Text(stringResource(R.string.take_changes, picked)) }
                }
            }
        },
        snackbarHost = snackbar,
    ) { padding ->
        LazyColumn(Modifier.padding(padding).fillMaxSize()) {
            item {
                Column(Modifier.padding(16.dp, 8.dp), Arrangement.spacedBy(6.dp)) {
                    Text(from.short + "  →  " + to.short, style = MaterialTheme.typography.titleSmall)
                    if (done == null) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text(stringResource(R.string.compare_progress))
                        TextButton(compare::stop) { Text(stringResource(R.string.stop_search)) }
                        Text(compare.progress, style = MaterialTheme.typography.bodySmall)
                    } else {
                        if (compare.partial) Text(stringResource(R.string.compare_partial), color = MaterialTheme.colorScheme.error)
                    }
                }
            }
            if (done != null) stickyHeader {
                Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).horizontalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp), Arrangement.spacedBy(8.dp)) {
                    for (v in Verdict.entries) if (count(v) > 0) FilterChip(v in active, { filters[v] = v !in active }, {
                        Text(stringResource(R.string.filter_count, stringResource(v.label), count(v)))
                    }, Modifier.heightIn(min = 48.dp))
                }
            }
            if (done != null && visible != null && rows.isEmpty()) item { Text(stringResource(R.string.no_differences), Modifier.padding(16.dp)) }
            items(rows) { row ->
                val path = (row.left ?: row.right!!).path
                val verdict = row.verdict
                val icon = when (verdict) {
                    Verdict.OnlyLeft -> Icons.Outlined.AddCircleOutline
                    Verdict.OnlyRight -> Icons.Outlined.RemoveCircleOutline
                    Verdict.Different -> Icons.Outlined.CompareArrows
                    Verdict.Same -> Icons.Outlined.CheckCircle
                    Verdict.Unsure -> Icons.Outlined.HelpOutline
                }
                Row(Modifier.fillMaxWidth().clickable { detail = row }.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (canCopy && row.canTake) {
                        val label = stringResource(R.string.choose, path)
                        Checkbox(path !in unchecked, { if (it) unchecked.remove(path) else unchecked[path] = true }, Modifier.semantics { contentDescription = label })
                    }
                    Column(Modifier.weight(1f).padding(horizontal = 8.dp)) {
                        Text(path)
                        row.right?.path?.takeIf { it != path }?.let { Text(it) }
                        Text(facts(row.left) + " → " + facts(row.right), style = MaterialTheme.typography.bodySmall)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(icon, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                            Text(stringResource(verdict.label), Modifier.padding(start = 6.dp), style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
                HorizontalDivider()
            }
        }
    }
    detail?.let { row ->
        AlertDialog(
            onDismissRequest = { detail = null },
            title = { Text(stringResource(row.verdict.label)) },
            text = { Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
                for ((side, item) in listOf(from to row.left, to to row.right)) {
                    Text(side.short, style = MaterialTheme.typography.labelMedium)
                    if (item != null) Text(item.path)
                    Text(facts(item))
                    if (item != null && !item.folder) {
                        item.size?.let { Text(exactSize(it)) }
                        item.modified?.let { Text(exactDate(it)) }
                        item.file?.let { file ->
                            TextButton({ model.showing.openCompared(file) }) { Text(stringResource(R.string.open)) }
                        }
                    }
                    HorizontalDivider()
                }
            } },
            confirmButton = { TextButton({ detail = null }) { Text(stringResource(R.string.ok)) } },
        )
    }
}

@Composable
internal fun SumsScreen(model: ArchiverModel, file: ArchiverModel.Shown, snackbar: @Composable () -> Unit) {
    val lines = model.checked
    val counts by produceState(emptyMap<State, Int>(), lines) {
        if (lines != null) value = withContext(Dispatchers.Default) { lines.groupingBy { ensureActive(); it.state }.eachCount() }
    }
    Scaffold(
        topBar = { Bar(file.name, { model.back() }) {} },
        bottomBar = { Bottom {
            if (lines == null) Button({ model.checking.checkFiles(file) }, Modifier.fillMaxWidth()) { Text(stringResource(R.string.check_files)) }
            OutlinedButton({ model.checking.asText(file) }, Modifier.fillMaxWidth()) { Text(stringResource(R.string.as_text)) }
        } },
        snackbarHost = snackbar,
    ) { padding ->
        LazyColumn(Modifier.padding(padding).fillMaxSize(), contentPadding = PaddingValues(16.dp)) {
            item {
                Text(file.key, style = MaterialTheme.typography.bodySmall)
                if (lines != null) {
                    Text(stringResource(R.string.sum_count, counts[State.Ok] ?: 0, counts[State.Differs] ?: 0, counts[State.Missing] ?: 0),
                        Modifier.padding(vertical = 8.dp), style = MaterialTheme.typography.titleMedium)
                    val skipped = (counts[State.Unreadable] ?: 0) + (counts[State.Refused] ?: 0)
                    if (skipped > 0) Text(stringResource(R.string.sum_skipped, skipped), color = MaterialTheme.colorScheme.error)
                }
            }
            items(lines.orEmpty()) { line ->
                val label = when (line.state) {
                    State.Ok -> R.string.identical
                    State.Differs -> R.string.different
                    State.Missing -> R.string.sum_missing
                    State.Unreadable -> R.string.sum_unreadable
                    State.Refused -> R.string.sum_refused
                }
                HorizontalDivider()
                Text(line.name, Modifier.padding(top = 8.dp))
                Text(stringResource(label), Modifier.padding(bottom = 8.dp), style = MaterialTheme.typography.labelLarge,
                    color = if (line.state == State.Ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
            }
        }
    }
}
