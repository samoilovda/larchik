package icu.samoilov.archiver.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import icu.samoilov.archiver.*
import icu.samoilov.archiver.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Everything that is going to sound, in the order of the folders; the one that sounds now is marked. Beside it the same music by artists
 * and by albums: a track chosen there is followed by the rest of its group.
 * @param close null when the list stands beside the player and does not go away
 */
@Composable
internal fun Queue(view: Playback, modifier: Modifier, close: (() -> Unit)?) {
    val context = LocalContext.current
    val tags by produceState(emptyMap<String, Tag>(), view.all) { value = tags(context) }
    var query by remember { mutableStateOf("") }
    var kind by remember { mutableStateOf<Group.Kind?>(null) }
    var open by remember { mutableStateOf<String?>(null) }
    val groups by produceState<List<Group>?>(null, view.all, tags, kind) {
        value = null
        val wanted = kind ?: return@produceState
        value = withContext(Dispatchers.Default) { groups(view.all.mapNotNull { it.file }, tags, wanted) }
    }
    val inner = groups?.find { it.key == open }
    // Back from a group: the list stands where it was, with the same words looked for.
    val places = Group.Kind.entries.associateWith { key(it) { rememberLazyListState() } }
    var sought by remember { mutableStateOf("") }
    val leave = { open = null; query = sought; sought = "" }
    BackHandler(close != null || query.isNotEmpty() || kind != null) {
        when {
            query.isNotEmpty() -> query = ""
            open != null -> leave()
            kind != null -> kind = null
            else -> close?.invoke()
        }
    }
    Column(modifier) {
        OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth().padding(16.dp, 4.dp), singleLine = true,
            placeholder = { Text(stringResource(R.string.queue_search)) },
            leadingIcon = { Icon(Icons.Outlined.Search, null) },
            trailingIcon = { if (query.isNotEmpty()) Tool(Icons.Outlined.Close, stringResource(R.string.stop_finding)) { query = "" } })
        PrimaryTabRow(if (kind == null) 0 else kind!!.ordinal + 1, containerColor = MaterialTheme.colorScheme.surface) {
            val choose = { to: Group.Kind? -> if (kind != to) { kind = to; open = null; query = ""; sought = "" } else if (open != null) leave() }
            Tab(kind == null, { choose(null) }, text = { Text(stringResource(R.string.queue), maxLines = 1, overflow = TextOverflow.Ellipsis) })
            Tab(kind == Group.Kind.Artist, { choose(Group.Kind.Artist) }, text = { Text(stringResource(R.string.artists), maxLines = 1, overflow = TextOverflow.Ellipsis) })
            Tab(kind == Group.Kind.Album, { choose(Group.Kind.Album) }, text = { Text(stringResource(R.string.albums), maxLines = 1, overflow = TextOverflow.Ellipsis) })
        }
        val words = query.trim()
        when {
            kind == null -> Coming(view, tags, words) { query = "" }
            inner != null -> key(inner.key) { Inside(view, inner, tags, words, leave) }
            else -> groups?.let { all -> key(kind) { Groups(all, tags, words, places.getValue(kind!!)) { sought = query; query = ""; open = it.key } } }
        }
    }
}

@Composable
private fun Coming(view: Playback, tags: Map<String, Tag>, words: String, chosen: () -> Unit) {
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
    view.part?.let { part ->
        Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant).padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(title(part), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            TextButton(Sound::whole, Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.play_everything)) }
        }
    }
    if (shown.isEmpty()) Nothing(stringResource(R.string.not_found), Modifier)
    else Runner(state, Modifier.fillMaxSize(), { shown.getOrNull(it)?.let { at -> view.items.getOrNull(at) }?.let { item -> heading(item.name, tags[item.file?.path]) } }) { LazyColumn(Modifier.fillMaxSize(), state) {
        itemsIndexed(shown, key = { _, index -> index }, contentType = { _, _ -> 0 }) { _, index ->
            val item = view.items.getOrNull(index) ?: return@itemsIndexed
            val tag = tags[item.file?.path]
            Track(tag?.title ?: item.name.substringBeforeLast('.'), listOfNotNull(tag?.artist, tag?.album).joinToString(" \u00b7 ").ifEmpty { item.file?.parentFile?.name.orEmpty() }, tag, index == view.at) { chosen(); Sound.go(index) }
        }
    } }
}

@Composable
private fun title(group: Group) = group.name ?: stringResource(if (group.kind == Group.Kind.Artist) R.string.no_artist else R.string.no_album)

@Composable
private fun Groups(all: List<Group>, tags: Map<String, Tag>, words: String, state: LazyListState, open: (Group) -> Unit) {
    val shown = remember(all, words) { if (words.isEmpty()) all else all.filter { group -> words.split(' ').all { word -> listOf(group.name, group.by).any { it?.contains(word, true) == true } } } }
    var before by remember { mutableStateOf(words) }
    LaunchedEffect(words) { if (words != before) { before = words; state.scrollToItem(0) } }
    if (shown.isEmpty()) Nothing(stringResource(R.string.not_found), Modifier)
    else Runner(state, Modifier.fillMaxSize(), { shown.getOrNull(it)?.name }) { LazyColumn(Modifier.fillMaxSize(), state) {
        itemsIndexed(shown, key = { _, group -> group.key }, contentType = { _, _ -> 0 }) { _, group ->
            val count = pluralStringResource(R.plurals.tracks, group.files.size, group.files.size)
            Track(title(group), listOfNotNull(group.by, count).joinToString(" \u00b7 "), tags[group.files.first().path], false, length = false) { open(group) }
        }
    } }
}

@Composable
private fun Inside(view: Playback, group: Group, tags: Map<String, Tag>, words: String, back: () -> Unit) {
    val shown = remember(group, tags, words) { if (words.isEmpty()) group.files else group.files.filter { matches(words, it.name, tags[it.path]) } }
    val state = rememberLazyListState()
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
        BackButton(back)
        Column(Modifier.weight(1f)) {
            Text(title(group), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            group.by?.let { Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        }
        Tool(Icons.Outlined.PlayArrow, stringResource(R.string.play_group)) { Sound.go(group, null) }
    }
    if (shown.isEmpty()) Nothing(stringResource(R.string.not_found), Modifier)
    else Runner(state, Modifier.fillMaxSize(), { shown.getOrNull(it)?.let { file -> tags[file.path]?.title ?: file.name } }) { LazyColumn(Modifier.fillMaxSize(), state) {
        itemsIndexed(shown, key = { _, file -> file.path }, contentType = { _, _ -> 0 }) { _, file ->
            val tag = tags[file.path]
            val below = if (group.kind == Group.Kind.Artist) tag?.album else tag?.artist.takeIf { it != group.by }
            Track(tag?.title ?: file.nameWithoutExtension, below ?: file.parentFile?.name.orEmpty(), tag, file == view.source) { Sound.go(group, file) }
        }
    } }
}

@Composable
private fun Track(title: String, below: String, tag: Tag?, now: Boolean, length: Boolean = true, act: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().background(if (now) colors.primaryContainer else colors.surface).clickable(onClick = act)
        .semantics { selected = now }.heightIn(min = 60.dp).padding(start = 16.dp, end = 28.dp), verticalAlignment = Alignment.CenterVertically) {
        val faint = if (now) colors.onPrimaryContainer else colors.onSurfaceVariant
        SmallCover(tag?.id ?: 0)
        Column(Modifier.weight(1f).padding(12.dp, 6.dp)) {
            Text(title, color = if (now) colors.onPrimaryContainer else colors.onSurface, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (below.isNotEmpty()) Text(below, color = faint, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (length && tag != null && tag.duration > 0) Text(time(tag.duration), color = faint, style = MaterialTheme.typography.bodySmall)
    }
}
