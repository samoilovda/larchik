package icu.samoilov.archiver

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.referentialEqualityPolicy
import icu.samoilov.archiver.engine.within
import icu.samoilov.archiver.ui.Cursor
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
    var selecting by mutableStateOf(false)
    val picking get() = selecting || selected.isNotEmpty()
    fun dropSelection() { selecting = false; selected = emptySet() }
    fun isPicked(path: String) = path.within(selected)

    var search by mutableStateOf<FileActions.Search?>(null, referentialEqualityPolicy())
    var searching: Job? = null
    var sorting: Job? = null
    var more by mutableStateOf<CompletableDeferred<Unit>?>(null)
    fun endSearch() {
        if (search != null && !choosing && archive == null) dropSelection()
        searching?.cancel(); sorting?.cancel(); more = null; search = null
    }

    val listKey get() = archive?.listKey ?: inside?.let { "inside/${it.text}" }
        ?: search?.let { "search/$folder/${it.chips}/${it.text}" } ?: folder?.path.orEmpty()
    fun sameList(): () -> Boolean {
        val at = folder
        val open = archive
        val query = search
        val key = listKey
        return { at == folder && open === archive && query === search && key == listKey }
    }

    val cursors = HashMap<String, Cursor>()
    val grids = HashMap<String, LazyGridState>()
    val lists = HashMap<String, LazyListState>()
    fun list(of: String) = lists.getOrPut(of, ::LazyListState)

    var revision by mutableStateOf<Revision?>(null)
    var archive by mutableStateOf<ArchiverModel.OpenArchive?>(null)
    val start get() = folder == null && archive == null
    /** Somebody went back to the recent archives here, and it is not a pane that has not been used yet. */
    var home = false
    val nested = NestedPasswords()
    val innerPaths = HashMap<File, String>()
    var flat by mutableStateOf(false)
    var inside by mutableStateOf<Inside?>(null)

    val copies = mutableSetOf<File>()
    fun forget() { revision = null; nested.clear(); innerPaths.clear(); copies.clear() }

    fun leave(open: ArchiverModel.OpenArchive) {
        archive = open.outer
        flat = false
        if (open.outer == null) { forget(); return }
        val key = innerPaths.remove(open.source) ?: return
        open.content.password?.let { nested.save(open.outer.source, key, it) }
    }

    fun question(wrong: Boolean, name: String = checkNotNull(archive).source.name, retry: (String) -> Unit): ArchiverModel.AskPassword {
        // Nobody has typed the one that did not fit.
        val open = archive
        val at = folder
        val guessed = open?.guessed == true && open.source.name == name
        return ArchiverModel.AskPassword(wrong && !guessed, name) {
            if (it != null && archive === open && folder == at) {
                if (guessed) archive = open.copy(guessed = false, content = open.content.copy(password = null))
                retry(it)
            }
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

    val canCompare get() = both.none { it.start || it.choosing || it.revision != null }

    private val needsFolder get() = other.start && (active.start || other === both.last() && !other.home)
    fun visible(split: Boolean) = if (split && !needsFolder) both else listOf(active)

    fun showOther(folder: File): Panel? {
        if (!needsFolder) return null
        return other.apply { dropSelection(); this.folder = folder }
    }

    fun backFromRoot(split: Boolean) {
        if (split && other.start) active = other
        else { active.folder = null; active.choosing = false; active.home = true }
    }
}
