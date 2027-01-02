package icu.samoilov.archiver.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import icu.samoilov.archiver.ArchiverModel
import icu.samoilov.archiver.R
import icu.samoilov.archiver.read.*

@Composable
internal fun Sheets(model: ArchiverModel, table: Table, fail: (Int) -> Unit) {
    var sheet by rememberSaveable { mutableIntStateOf(0) }
    Column(Modifier.fillMaxSize()) {
        LazyRow(contentPadding = PaddingValues(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(table.sheets.size) { i ->
                FilterChip(i == sheet, { sheet = i }, { Text(table.sheets[i].ifBlank { (i + 1).toString() }, maxLines = 1) })
            }
        }
        key(sheet) {
            val list = rememberLazyListState()
            var page by remember { mutableStateOf<SheetPage?>(null) }
            LaunchedEffect(table) {
                readSafely(fail) {
                    sheetPages(table.rows(sheet), snapshotFlow { list.firstVisibleItemIndex }).collect { page = it }
                }
            }
            val loaded = page
            when {
                loaded == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                loaded.count == 0 -> Text(stringResource(R.string.empty), Modifier.align(Alignment.CenterHorizontally))
                else -> Cells(model, loaded.count, loaded.widths, list, loaded::get)
            }
        }
    }
}
