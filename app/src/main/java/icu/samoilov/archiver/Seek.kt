package icu.samoilov.archiver

import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.viewModelScope
import icu.samoilov.archiver.engine.Grep
import kotlinx.coroutines.*
import java.io.File
import java.io.IOException

/** Looks for words inside files: texts, documents, tables, PDFs and whatever lies in archives. */
internal class SeekView(private val model: ArchiverModel, val folder: File?, private val sources: List<File>, text: String) : Tools.Tool() {
    override val under get() = true
    /** @property entry of an archive, with the one inside it after a line of its own */
    class Group(val file: File, val entry: String, val inner: String, val hits: List<Grep.Hit>, val more: Long = 0)

    var text by mutableStateOf(text)
    /** What the results on screen are for. */
    var asked by mutableStateOf<String?>(null); private set
    var groups by mutableStateOf<List<Group>>(emptyList()); private set
    var problems by mutableStateOf<List<Grep.Problem>>(emptyList()); private set
    var percent by mutableStateOf<Int?>(null); private set
    var looked by mutableStateOf(0L); private set
    /** There is more of it than anybody will read. */
    var cut by mutableStateOf(false); private set
    /** PDFs that this Android cannot look into. */
    var blind by mutableStateOf(0); private set

    fun stop() { job?.cancel(); percent = null }

    fun seek() {
        val query = text.trim()
        if (query.length < 2) return
        val before = job
        asked = query
        groups = emptyList(); problems = emptyList(); looked = 0; cut = false; blind = 0; percent = 0
        before?.cancel()
        job = model.viewModelScope.launch {
            before?.join()
            try { withContext(Dispatchers.IO) { run(query) } }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { model.error = model.describe(e) }
            percent = null
        }
    }

    private suspend fun run(query: String) {
        val files = mutableListOf<File>()
        for (source in sources) {
            if (source.isFile) files += source
            else walk(source, {}) { file, info ->
                if (info.isDirectory) return@walk file == source || !file.name.startsWith('.') && file.name != Trash.FOLDER
                if (!file.name.startsWith('.')) files += file
                true
            }
        }
        val (pdfs, others) = files.partition { Preview.isPdf(it.name) }
        // Gathered here and shown a few times a second: thousands of lines one by one would hold the screen.
        val found = LinkedHashMap<Triple<String, String, String>, Pair<MutableList<Grep.Hit>, LongArray>>()
        val failed = mutableListOf<Grep.Problem>()
        var shown = 0L
        fun show(done: Int?, force: Boolean = false) {
            val now = System.nanoTime()
            if (!force && now - shown < 200_000_000) return
            shown = now
            val list = found.map { (key, value) -> Group(File(key.first), key.second, key.third, value.first.toList(), value.second[0]) }
            val bad = failed.toList()
            model.viewModelScope.launch { if (asked == query && percent != null) { groups = list; problems = bad; if (done != null) percent = done } }
        }
        fun at(path: String, entry: String, inner: String) = found.getOrPut(Triple(path, entry, inner)) { mutableListOf<Grep.Hit>() to LongArray(1) }
        val share = if (pdfs.isEmpty()) 100 else if (others.isEmpty()) 0 else 70
        if (others.isNotEmpty()) model.archiver.grep(query, others, LIMIT) { line ->
            when (line) {
                is Grep.Hit -> { at(line.path, line.entry, line.inner).first += line; show(null) }
                is Grep.More -> at(line.path, line.entry, line.inner).second[0] = line.count
                is Grep.Problem -> failed += line
                is Grep.Progress -> show(line.percent * share / 100)
                is Grep.Done -> model.viewModelScope.launch { looked = line.files; cut = line.limited }
            }
        }
        if (pdfs.isNotEmpty() && Build.VERSION.SDK_INT >= 35) for ((i, pdf) in pdfs.withIndex()) {
            currentCoroutineContext().ensureActive()
            try {
                val (hits, more) = pages(pdf, query)
                if (hits.isNotEmpty()) at(pdf.path, "", "").let { it.first += hits; it.second[0] = more }
            } catch (e: CancellationException) { throw e }
            catch (_: SecurityException) { failed += Grep.Problem(pdf.path, "", "", "locked", "") }
            catch (_: Exception) { failed += Grep.Problem(pdf.path, "", "", "damaged", "") }
            show(share + (i + 1) * (100 - share) / pdfs.size)
        }
        show(100, force = true)
        withContext(Dispatchers.Main) { if (Build.VERSION.SDK_INT < 35) blind = pdfs.size }
    }

    @androidx.annotation.RequiresApi(35)
    private suspend fun pages(file: File, query: String): Pair<List<Grep.Hit>, Long> {
        val hits = mutableListOf<Grep.Hit>()
        var more = 0L
        file.renderer().use { pdf ->
            for (i in 0 until pdf.pageCount) {
                currentCoroutineContext().ensureActive()
                val text = pdf.openPage(i).use { page -> page.textContents.joinToString(" ") { it.text } }.replace(blanks, " ")
                for (range in Table.find(text, query)) {
                    if (hits.size >= EACH) { more++; continue }
                    val from = (range.first - 40).coerceAtLeast(0)
                    hits += Grep.Hit(file.path, "", "", "g${i + 1}", range.first - from, range.last + 1 - range.first, text.substring(from, (range.last + 80).coerceAtMost(text.length)))
                }
            }
        }
        return hits to more
    }

    fun open(group: Group, hit: Grep.Hit?) {
        val query = asked ?: return
        if (group.entry.isEmpty()) {
            val line = hit?.place?.takeIf { it.startsWith("l") }?.drop(1)?.toIntOrNull()
            if (Preview.shows(group.file.name)) { model.showing.goal = ArchiverModel.Goal(group.file, query, line); model.showing.look(group.file, listOf(group.file)) }
            else model.work(R.string.opening) { if (!model.showing.show(group.file)) throw IOException(group.file.name) }
        } else model.tools.openFound(this, group)
    }

    companion object {
        private const val LIMIT = 3000
        private const val EACH = 20
        private val blanks = Regex("\\s+")
    }
}
