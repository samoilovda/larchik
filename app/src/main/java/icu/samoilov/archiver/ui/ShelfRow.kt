package icu.samoilov.archiver.ui

import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BookmarkRemove
import androidx.compose.material.icons.outlined.PhoneAndroid
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import icu.samoilov.archiver.ArchiverModel
import icu.samoilov.archiver.R
import icu.samoilov.archiver.Shelf

/** Books and documents being read, each one tap away from the page it was left at. */
@Composable
internal fun ShelfRow(model: ArchiverModel) {
    val items = Shelf.items.filterNot { it.file in Shelf.missing }
    if (items.isEmpty()) return
    Column(Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.shelf), Modifier.padding(16.dp, 8.dp).semantics { heading() }, style = MaterialTheme.typography.titleMedium)
        LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(items, key = { it.file.path }) { Card(model, it) }
        }
    }
}

@Composable
private fun Card(model: ArchiverModel, item: Shelf.Item) {
    var menu by remember { mutableStateOf(false) }
    val more = stringResource(R.string.more_actions)
    Box {
        Surface(Modifier.width(if (largeText()) 260.dp else 200.dp).clip(MaterialTheme.shapes.medium).combinedClickable(onLongClickLabel = more, onLongClick = { menu = true }) { model.showing.openShelf(item.file) },
            MaterialTheme.shapes.medium, MaterialTheme.colorScheme.surfaceContainer) {
            Column(Modifier.padding(12.dp), Arrangement.spacedBy(8.dp)) {
                Row(Modifier.heightIn(min = 44.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
                    Tile(item.file.name, false, false, small = true, card = false)
                    Text(item.title, style = MaterialTheme.typography.bodyMedium, maxLines = 2, minLines = 2, overflow = TextOverflow.Ellipsis)
                }
                LinearProgressIndicator({ item.percent / 100f }, Modifier.fillMaxWidth(), drawStopIndicator = {})
                Text(item.pages?.let { stringResource(R.string.one_of, item.page + 1, it) } ?: stringResource(R.string.read_progress, item.percent),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        DropdownMenu(menu, { menu = false }) {
            MoreScope { menu = false }.apply {
                item(R.string.show_in_folder, Icons.Outlined.FolderOpen) { model.reveal(item.file, false) }
                item(R.string.carry, Icons.Outlined.PhoneAndroid) { model.carry.send() }
                item(R.string.shelf_remove, Icons.Outlined.BookmarkRemove) { Shelf.remove(item) }
            }
        }
    }
}
