package icu.samoilov.archiver.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import icu.samoilov.archiver.*
import icu.samoilov.archiver.R

/**
 * Everything that is going to sound, in the order of the folders; the one that sounds now is marked.
 * @param close null when the list stands beside the player and does not go away
 */
@Composable
internal fun Queue(view: Playback, modifier: Modifier, close: (() -> Unit)?) {
    val context = LocalContext.current
    val tags by produceState(emptyMap<String, Tag>(), view.items) { value = tags(context) }
    var query by remember { mutableStateOf("") }
    BackHandler(close != null || query.isNotEmpty()) { if (query.isEmpty()) close?.invoke() else query = "" }
    val words = query.trim()
    val shown = remember(view.items, tags, words) {
        if (words.isEmpty()) view.items.indices.toList()
        else view.items.indices.filter { val item = view.items[it]; matches(words, item.name, tags[item.file?.path]) }
    }
    val state = rememberLazyListState((view.at - 2).coerceAtLeast(0))
    var before by remember { mutableIntStateOf(view.at) }
    LaunchedEffect(view.at, words.isEmpty(), view.items) {
        if (words.isNotEmpty()) { before = -1; return@LaunchedEffect }
        val seen = state.layoutInfo.visibleItemsInfo.map { it.index }
        // Whoever has scrolled away to look for something is not to be carried back.
        val follow = before < 0 || before in seen
        before = view.at
        if (follow && !state.isScrollInProgress && view.at !in seen) state.scrollToItem((view.at - 2).coerceAtLeast(0))
    }
    LaunchedEffect(words) { if (words.isNotEmpty()) state.scrollToItem(0) }
    Column(modifier) {
        OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth().padding(16.dp, 4.dp), singleLine = true,
            placeholder = { Text(stringResource(R.string.queue_search)) },
            leadingIcon = { Icon(Icons.Outlined.Search, null) },
            trailingIcon = { if (query.isNotEmpty()) Tool(Icons.Outlined.Close, stringResource(R.string.stop_finding)) { query = "" } })
        if (shown.isEmpty()) Nothing(stringResource(R.string.not_found), Modifier)
        else Runner(state, Modifier.fillMaxSize(), { shown.getOrNull(it)?.let { at -> heading(view.items[at].name, tags[view.items[at].file?.path]) } }) { LazyColumn(Modifier.fillMaxSize(), state) {
            itemsIndexed(shown, key = { _, index -> index }, contentType = { _, _ -> 0 }) { _, index ->
                val item = view.items[index]
                val tag = tags[item.file?.path]
                val now = index == view.at
                val colors = MaterialTheme.colorScheme
                Row(Modifier.fillMaxWidth().background(if (now) colors.primaryContainer else colors.surface).clickable { query = ""; Sound.go(index) }
                    .semantics { selected = now }.heightIn(min = 56.dp).padding(end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    val faint = if (now) colors.onPrimaryContainer else colors.onSurfaceVariant
                    Text("${index + 1}", Modifier.widthIn(min = 56.dp).padding(horizontal = 8.dp), color = faint, textAlign = TextAlign.End, style = MaterialTheme.typography.bodySmall)
                    Column(Modifier.weight(1f).padding(vertical = 6.dp)) {
                        Text(heading(item.name, tag), color = if (now) colors.onPrimaryContainer else colors.onSurface, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        val below = tag?.album ?: item.file?.parentFile?.name.orEmpty()
                        if (below.isNotEmpty()) Text(below, color = faint, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (tag != null && tag.duration > 0) Text(time(tag.duration), Modifier.padding(start = 8.dp), color = faint, style = MaterialTheme.typography.bodySmall)
                }
            }
        } }
    }
}
