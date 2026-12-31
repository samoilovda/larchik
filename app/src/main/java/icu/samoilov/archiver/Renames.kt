package icu.samoilov.archiver

import icu.samoilov.archiver.engine.RustCore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.BasicFileAttributes
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID

object Renames {
    enum class Case { Lower, Upper, First }
    enum class Date { Day, Time }
    enum class Problem { Empty, Forbidden, LongName, Group, Taken }
    data class Counter(val start: Int = 1, val digits: Int = 1, val step: Int = 1) {
        init { require(digits in 1..255) }
        fun at(i: Int): String {
            val n = start + i.toLong() * step
            return (if (n < 0) "-" else "") + kotlin.math.abs(n).toString().padStart(digits, '0')
        }
    }

    data class Rule(
        val find: String = "", val replace: String = "", val ignoreCase: Boolean = false,
        val prefix: String = "", val suffix: String = "", val counter: Counter? = null,
        val case: Case? = null, val date: Date? = null, val extension: Boolean = false,
        /** The old name goes: only what is added stays. */
        val fresh: Boolean = false,
    ) {
        private val format = DateTimeFormatter.ofPattern(if (date == Date.Time) "yyyy-MM-dd_HH-mm" else "yyyy-MM-dd", Locale.ROOT)

        internal fun name(file: File, index: Int): String {
            val dot = file.name.lastIndexOf('.')
            val end = if (extension || dot <= 0 || Files.isDirectory(file.toPath(), NOFOLLOW_LINKS)) file.name.length else dot
            var stem = file.name.take(end)
            if (find.isNotEmpty()) stem = stem.replace(find, replace, ignoreCase)
            stem = when (case) {
                Case.Lower -> stem.lowercase()
                Case.Upper -> stem.uppercase()
                Case.First -> stem.replaceFirstChar { it.uppercase() }
                null -> stem
            }
            val stamp = if (date == null) "" else format.format(Instant.ofEpochMilli(
                Files.getLastModifiedTime(file.toPath(), NOFOLLOW_LINKS).toMillis()).atZone(ZoneId.systemDefault()))
            var name = prefix + (if (fresh) "" else stem) + suffix
            for (part in listOf(counter?.at(index).orEmpty(), stamp)) if (part.isNotEmpty())
                name += (if (name.isEmpty() || name.last() in " _-.()[]") "" else "_") + part
            return name + file.name.drop(end)
        }
    }

    data class Row(val file: File, val name: String, val problem: Problem?) {
        val unchanged get() = file.name == name
    }

    suspend fun plan(files: List<File>, rule: Rule): List<Row> = withContext(Dispatchers.IO) {
        plan(files.mapIndexed { i, file -> currentCoroutineContext().ensureActive(); file to rule.name(file, i) }.toMap())
    }

    suspend fun plan(names: Map<File, String>): List<Row> = withContext(Dispatchers.IO) {
        val outside = hashSetOf<File>()
        val sources = names.keys.map { it.absoluteFile }.toSet()
        for (parent in sources.map { it.parentFile!! }.distinct()) {
            for (child in parent.listFiles() ?: throw IOException(parent.path)) {
                currentCoroutineContext().ensureActive()
                if (child !in sources) outside += parent.resolve(child.name.storageKey())
            }
        }
        val targets = names.map { (file, name) -> file.absoluteFile.resolveSibling(name.storageKey()) }
        val counts = targets.groupingBy { it }.eachCount()
        names.entries.mapIndexed { i, (file, name) ->
            currentCoroutineContext().ensureActive()
            val problem = when {
                name.isBlank() -> Problem.Empty
                name.toByteArray().size > 255 -> Problem.LongName
                !Disk.allowed(name) -> Problem.Forbidden
                counts.getValue(targets[i]) > 1 -> Problem.Group
                targets[i] in outside -> Problem.Taken
                else -> null
            }
            Row(file, name, problem)
        }
    }

    data class Move(val from: File, val to: File, internal val key: String)
    data class Done(val journal: File, val moves: List<Move>, val complete: Boolean, val error: IOException? = null)

    private fun key(file: File): String {
        val info = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        if (!info.isRegularFile && !info.isDirectory) throw IOException(file.path)
        return listOf(info.fileKey(), info.size(), info.lastModifiedTime()).joinToString("/")
    }

    private fun move(from: File, to: File, expected: String) {
        if (key(from) != expected) throw IOException(from.path)
        if (Files.exists(to.toPath(), NOFOLLOW_LINKS)) throw FileAlreadyExistsException(to.path)
        Files.move(from.toPath(), to.toPath())
    }

    private fun RandomAccessFile.line(text: String) {
        write((text + "\n").toByteArray())
        fd.sync()
    }

    /** The journal stays in private storage. Write each intent before moving, so a kill between the two is recoverable. */
    suspend fun execute(rows: List<Row>, journal: File, before: (Move) -> Unit = {}): Done = withContext(Dispatchers.IO) {
        require(rows.none { it.problem != null || !Disk.allowed(it.name) })
        val first = mutableListOf<Move>()
        val last = mutableListOf<Move>()
        val done = mutableListOf<Move>()
        if (!journal.createNewFile()) throw FileAlreadyExistsException(journal.path)
        try {
            for (row in rows) {
                currentCoroutineContext().ensureActive()
                if (row.unchanged) continue
                val source = row.file.absoluteFile
                val temp = source.resolveSibling(".larchik-" + UUID.randomUUID() + ".part")
                val key = key(source)
                first += Move(source, temp, key)
                last += Move(temp, source.resolveSibling(row.name), key)
            }
            RandomAccessFile(journal, "rw").use { log ->
                for (step in first + last) {
                    currentCoroutineContext().ensureActive()
                    log.line(listOf(step.from.path, step.to.path, step.key).joinToString("\t") { RustCore.escape(it) })
                    before(step)
                    currentCoroutineContext().ensureActive()
                    move(step.from, step.to, step.key)
                    done += step
                }
                log.line("=")
            }
            Done(journal, done, true)
        } catch (e: IOException) { Done(journal, done, false, e) }
    }

    suspend fun read(journal: File): Done = withContext(Dispatchers.IO) {
        val moves = mutableListOf<Move>()
        var complete = false
        val text = journal.readText()
        for (line in text.substringBeforeLast('\n', "").lineSequence()) {
            currentCoroutineContext().ensureActive()
            when (line) {
                "" -> continue
                "=" -> complete = true
                "<" -> complete = false
                "-" -> { moves.removeAt(moves.lastIndex); complete = false }
                else -> {
                    val fields = line.split('\t').map(RustCore::unescape)
                    if (fields.size != 3) throw IOException(journal.path)
                    moves += Move(File(fields[0]), File(fields[1]), fields[2])
                }
            }
        }
        // The last intent may be unwritten on disk, or already undone before the "-" reached the journal.
        val last = moves.lastOrNull()
        if (!complete && last != null && Files.exists(last.from.toPath(), NOFOLLOW_LINKS) && key(last.from) == last.key &&
            (!Files.exists(last.to.toPath(), NOFOLLOW_LINKS) || key(last.to) != last.key))
            moves.removeAt(moves.lastIndex)
        Done(journal, moves, complete)
    }

    suspend fun undo(done: Done, before: (Move) -> Unit = {}): Done = withContext(Dispatchers.IO) {
        val journal = done.journal
        val left = done.moves.toMutableList()
        try {
            RandomAccessFile(journal, "rw").use { log ->
                var end = log.length()
                while (end > 0) {
                    log.seek(end - 1)
                    if (log.read() == 10) break
                    end--
                }
                log.setLength(end)
                log.seek(end)
                var intents = 0
                journal.useLines { lines ->
                    for (line in lines) {
                        currentCoroutineContext().ensureActive()
                        if (line == "-") intents-- else if ('\t' in line) intents++
                    }
                }
                if (intents == left.size + 1) log.line("-")
                else if (intents != left.size) throw IOException(journal.path)
                log.line("<")
                while (left.isNotEmpty()) {
                    currentCoroutineContext().ensureActive()
                    val step = left.last()
                    before(step)
                    currentCoroutineContext().ensureActive()
                    move(step.to, step.from, step.key)
                    left.removeAt(left.lastIndex)
                    log.line("-")
                }
            }
            Done(journal, left, true)
        } catch (e: IOException) { Done(journal, left, false, e) }
    }
}
