package icu.samoilov.archiver

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.referentialEqualityPolicy
import icu.samoilov.archiver.engine.within
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import java.io.File

internal class Panel {
    var folder by mutableStateOf<File?>(null)
    var page by mutableStateOf(FolderPage())
    var counts by mutableStateOf<Map<File, Int>>(emptyMap())
    var weights by mutableStateOf<Map<File, Long>>(emptyMap())
    var refreshing: Job? = null
    var weighing: Job? = null
    var revealed by mutableStateOf<File?>(null)
    var choosing by mutableStateOf(false)
    var selected by mutableStateOf<Set<String>>(emptySet())
    fun isPicked(path: String) = path.within(selected)

    var search by mutableStateOf<FileActions.Search?>(null, referentialEqualityPolicy())
    var searching: Job? = null
    var more by mutableStateOf<CompletableDeferred<Unit>?>(null)
    fun endSearch() { searching?.cancel(); more = null; search = null }

    val lists = HashMap<String, LazyListState>()
    fun list(of: String) = lists.getOrPut(of, ::LazyListState)

    var archive by mutableStateOf<ArchiverModel.OpenArchive?>(null)
    val nested = NestedPasswords()
    val innerPaths = HashMap<File, String>()
    var flat by mutableStateOf(false)
    var inside by mutableStateOf<Inside?>(null)

    val copies = mutableSetOf<File>()
    fun forget() { nested.clear(); innerPaths.clear(); copies.clear() }

    fun question(wrong: Boolean, retry: (String) -> Unit): ArchiverModel.AskPassword {
        // Nobody has typed the one that did not fit.
        val guessed = archive?.guessed == true
        return ArchiverModel.AskPassword(wrong && !guessed) {
            if (it != null) { if (guessed) archive = archive?.let { open -> open.copy(guessed = false, content = open.content.copy(password = null)) }; retry(it) }
        }
    }

    fun reveal(entry: String) {
        archive = archive?.copy(path = entry.substringBeforeLast('/', ""), finding = null)
        selected = setOf(entry)
        revealed = File(entry)
    }
}

internal class Panels {
    val both = listOf(Panel(), Panel())
    var active by mutableStateOf(both.first())
    val other get() = if (active === both.first()) both.last() else both.first()
}
