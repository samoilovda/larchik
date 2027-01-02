package icu.samoilov.archiver

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.viewModelScope
import icu.samoilov.archiver.engine.ArchiveError
import icu.samoilov.archiver.engine.Step
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

internal class Comparison(model: ArchiverModel) {
    class Side(val panel: Panel, root: File) {
        val open = panel.archive
        val folder = panel.folder
        private val same = panel.sameList()
        val current get() = panel.revision == null && same()
        val tree = if (open != null) Compare.Inside(open.content.entries, open.path) else Compare.Folder(checkNotNull(folder))
        val path = if (open == null) folder!!.path else
            (generateSequence(open) { it.outer }.toList().asReversed().mapIndexed { i, a ->
                (if (i == 0) a.source.path else a.source.name) + "/" + a.path
            }).joinToString("/").replace("//", "/")
        val short = path.removePrefix(root.path + "/")
    }

    val sides = model.panels.both.map { Side(it, model.root) }
    val filters = mutableStateMapOf<Compare.Verdict, Boolean>()
    val unchecked = mutableStateMapOf<String, Boolean>()
    var swapped by mutableStateOf(false); private set
    fun swap() { swapped = !swapped; unchecked.clear() }
    val from get() = sides[if (swapped) 1 else 0]
    val to get() = sides[if (swapped) 0 else 1]
    var result by mutableStateOf<Compare.Result?>(null)
    var partial by mutableStateOf(false)
    var progress by mutableStateOf("")
    private val scan = model.viewModelScope.launch {
        val rows = mutableListOf<Compare.Row>()
        var last = 0L
        try {
            val done = Compare.compare(from.tree, to.tree, { rows += it }) {
                val now = System.nanoTime()
                if (now - last > 100_000_000) { progress = it; last = now }
            }
            if (sides.all { it.current }) result = done else if (model.comparison === this@Comparison) model.comparison = null
        } catch (_: CancellationException) {
            if (model.comparison === this@Comparison) withContext(NonCancellable) {
                val done = withContext(Dispatchers.Default) { Compare.Result(rows) }
                if (model.comparison !== this@Comparison) return@withContext
                if (sides.all { it.current }) { partial = true; result = done } else model.comparison = null
            }
        } catch (e: Throwable) {
            if (e !is Exception && e !is OutOfMemoryError) throw e
            if (model.comparison !== this@Comparison) return@launch
            model.comparison = null
            model.error = model.describe(e)
        }
    }
    fun stop() = scan.cancel()
}

internal inline fun comparisonSource(part: File, password: String?, privateFolder: () -> File) =
    if (password == null) part.resolve("source") else privateFolder()

internal fun ArchiverModel.takeChecked(compare: Comparison, rows: List<Compare.Row>, password: String? = compare.from.open?.content?.password) {
    val from = compare.from
    val to = compare.to
    val home = to.folder ?: return
    if (to.open != null || rows.isEmpty() || comparison !== compare || !to.current || !from.current) return
    work(R.string.copying, { takeChecked(compare, rows, it) }, from.panel, into = home) {
        val gone = mutableListOf<Trash.Thrown>()
        var copying = false
        try {
            withContext(Dispatchers.IO) {
                val part = scratch.temporary(home)
                val source = comparisonSource(part, password) { scratch.temporary() }
                try {
                    if (!part.mkdir()) throw ArchiveError(words(R.string.no_place))
                    val open = from.open
                    if (open != null) {
                        val paths = rows.map { ensureActive(); listOf(open.path, it.left!!.path).filter(String::isNotEmpty).joinToString("/") }
                        paths.forEach { ensureActive(); if (it.split('/').any { name -> !Disk.allowed(name) }) throw ArchiveError(words(R.string.no_file)) }
                        archiver.extract(open.content.copy(password = password), source, paths, progress = ::advance)
                    }
                    val base = if (open == null) from.folder!! else if (open.path.isEmpty()) source else child(source, open.path)
                    val total = rows.sumOf { ensureActive(); it.left!!.size ?: 0L }
                    val buffer = ByteArray(128 * 1024)
                    var done = 0L
                    copying = true
                    for (row in rows) {
                        ensureActive()
                        if (!from.current || !to.current || comparison !== compare) break
                        val item = row.left!!
                        val file = child(base, item.path)
                        val old = takeRow(row, file, home, part.resolve("copy"), buffer, ::trash, ::restore) {
                            done += it
                            if (total > 0) advance(Step((done * 100 / total).toInt(), done, total))
                        }
                        if (old != null) gone += old
                        media.added(home.resolve(row.right?.path ?: item.path))
                    }
                } finally {
                    if (source.parentFile != part) scratch.discard(source, false)
                    scratch.discard(part, false)
                }
            }
        } finally {
            if (gone.isNotEmpty()) actions.thrown = gone
            if (copying && comparison === compare) {
                comparison = null
                if (to.current && from.current) { activate(to.panel); to.panel.dropSelection() }
            }
        }
    }
}
