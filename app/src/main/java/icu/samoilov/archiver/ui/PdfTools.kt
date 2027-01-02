package icu.samoilov.archiver.ui

import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.annotation.RequiresApi
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import icu.samoilov.archiver.ArchiverModel
import icu.samoilov.archiver.PdfMatch
import icu.samoilov.archiver.R
import kotlinx.coroutines.*

@RequiresApi(35)
@Composable
internal fun PdfSearch(model: ArchiverModel, view: ArchiverModel.Document, go: (PdfMatch) -> Unit) {
    var text by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var index by remember { mutableIntStateOf(0) }
    val results = remember { mutableStateListOf<PdfMatch>() }
    fun show(i: Int) {
        if (results.isEmpty()) return
        index = i.mod(results.size)
        val hit = results[index]
        view.highlight = hit
        go(hit)
    }
    fun clear() {
        results.clear()
        view.matches.clear()
        view.highlight = null
    }
    fun close() {
        view.searching = false
        clear()
    }
    BackHandler(onBack = ::close)
    LaunchedEffect(view, text) {
        clear()
        busy = text.isNotBlank()
        if (!busy) return@LaunchedEffect
        val still = model.documents.current()
        val query = text.trim()
        fun current() = still() && model.viewing === view && view.searching && text.trim() == query
        delay(250)
        try {
            if (!current()) return@LaunchedEffect
            withContext(Dispatchers.IO) {
                view.pages.read(model.words(R.string.doc_bad)) { pdf ->
                    for (i in 0 until pdf.pageCount) {
                        ensureActive()
                        val hits = pdf.openPage(i).use { page -> page.searchText(query).map { ensureActive(); PdfMatch(i, it.bounds) } }
                        check(view.pages.unchanged())
                        if (hits.isNotEmpty()) withContext(Dispatchers.Main) {
                            if (!current()) throw CancellationException()
                            view.matches[i] = hits
                            results.addAll(hits)
                            if (view.highlight == null) show(0)
                        }
                    }
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) {
            if (current()) { clear(); model.error = model.words(R.string.doc_bad) }
        }
        finally { if (current()) busy = false }
    }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(text, { text = it }, Modifier.weight(1f).focusRequester(focus), singleLine = true, label = { Text(stringResource(R.string.doc_find)) },
            supportingText = {
                when {
                    results.isNotEmpty() -> Text(stringResource(R.string.one_of, index + 1, results.size))
                    busy -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    text.isNotBlank() -> Text(stringResource(R.string.not_found))
                }
            })
        Tool(Icons.Outlined.KeyboardArrowUp, stringResource(R.string.doc_prev)) { show(index - 1) }
        Tool(Icons.Outlined.KeyboardArrowDown, stringResource(R.string.doc_next)) { show(index + 1) }
        Tool(Icons.Outlined.Close, stringResource(R.string.stop_finding)) { close() }
    }
}
