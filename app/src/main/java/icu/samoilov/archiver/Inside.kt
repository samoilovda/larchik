package icu.samoilov.archiver

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.viewModelScope
import icu.samoilov.archiver.engine.Archive
import icu.samoilov.archiver.engine.ArchiveError
import icu.samoilov.archiver.engine.Listing
import icu.samoilov.archiver.engine.PasswordNeeded
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** The copy in the cache gets a different name every time. The path in its parent stays. */
internal class NestedPasswords {
    private val saved = HashMap<Pair<File, String>, String>()
    fun save(outer: File, path: String, password: String) { saved[outer to path] = password }
    fun get(outer: File, path: String) = saved[outer to path]
    fun clear() = saved.clear()
}

internal suspend fun matches(archive: Archive, query: String): List<String> {
    val job = currentCoroutineContext()
    val fits = FileActions.matcher(query)
    return Listing.find(archive.entries) { job.ensureActive(); fits(it) }.map { it.path }
}

/** Keep just the matching paths, never the listings of all the archives. */
internal class Inside(private val model: ArchiverModel, private val sources: List<File>) {
    class Group(val file: File, val paths: List<String> = emptyList(), val problem: String? = null, val locked: Boolean = false, val password: String? = null)
    var text by mutableStateOf(""); private set
    var groups by mutableStateOf<List<Group>>(emptyList()); private set
    var reading by mutableStateOf<File?>(null); private set
    var stopped by mutableStateOf(false); private set
    private var job: Job? = null
    var hit: String? = null

    fun stop() {
        job?.cancel()
        if (reading != null) stopped = true
        reading = null
    }

    fun find(value: String) {
        stop()
        text = value
        groups = emptyList()
        stopped = false
        if (value.isNotBlank()) read(sources, null)
    }

    fun retry(group: Group, password: String) = read(listOf(group.file), password)

    private fun read(files: List<File>, password: String?) {
        val query = text.trim()
        reading = files.first()
        val previous = job
        job = model.viewModelScope.launch {
            previous?.join()
            if (password == null) delay(250)
            for (file in files) {
                reading = file
                val group = try {
                    withContext(Dispatchers.IO) {
                        val gaps = Storage.gaps(file)
                        if (gaps.isNotEmpty()) throw ArchiveError(model.words(R.string.no_pieces, model.extracting.listed(gaps)))
                        model.archiver.inspect(file, password) { open ->
                            if (open.damaged) throw ArchiveError(model.words(R.string.list_damaged))
                            Group(file, matches(open, query), password = password)
                        }
                    }
                } catch (e: CancellationException) { throw e }
                catch (e: PasswordNeeded) { Group(file, problem = model.words(if (e.wrong) R.string.password_wrong else R.string.password_needed), locked = true) }
                catch (e: Exception) { Group(file, problem = model.describe(e)) }
                if (password != null) groups = groups.filterNot { it.file == file }
                if (group.paths.isNotEmpty() || group.problem != null) groups = groups + group
            }
            reading = null
        }
    }

    suspend fun finish() { stop(); job?.join() }
}
