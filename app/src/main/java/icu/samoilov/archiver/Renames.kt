package icu.samoilov.archiver

import icu.samoilov.archiver.engine.RustCore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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

    private fun allowed(name: String) = Disk.allowed(name) && !name.startsWith(".larchik-", true)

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
                !allowed(name) -> Problem.Forbidden
                counts.getValue(targets[i]) > 1 -> Problem.Group
                targets[i] in outside -> Problem.Taken
                else -> null
            }
            Row(file, name, problem)
        }
    }

    data class Move(val from: File, val to: File, internal val key: String)
    data class Done(val journal: File, val moves: List<Move>, val complete: Boolean, val error: IOException? = null)

    internal suspend fun needsRecovery(work: () -> Job?, pending: suspend () -> Boolean): Boolean {
        while (true) {
            val job = work()
            if (job != null && !job.isCompleted) { job.join(); continue }
            val needed = pending()
            // Work started during the read may have changed the journal.
            if (work() === job) return needed
        }
    }

    internal suspend fun pending(journal: File): Boolean = withContext(Dispatchers.IO) {
        if (Files.notExists(journal.toPath())) return@withContext false
        val done = read(journal)
        if (!done.complete && done.moves.isNotEmpty()) return@withContext true
        Files.delete(journal.toPath())
        false
    }

    private fun info(file: File): BasicFileAttributes {
        val info = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        if (!info.isRegularFile && !info.isDirectory) throw IOException(file.path)
        return info
    }

    private fun BasicFileAttributes.key() = if (isDirectory) "dir" else "${size()}/${lastModifiedTime()}"

    // Older journals recorded size and time even for folders, without the type.
    private fun BasicFileAttributes.matches(expected: String) =
        if (expected.startsWith("old/")) expected == "old/${size()}/${lastModifiedTime()}" else key() == expected

    private fun move(from: File, to: File, expected: String): String {
        val before = info(from)
        if (!before.matches(expected)) throw IOException(from.path)
        if (Files.exists(to.toPath(), NOFOLLOW_LINKS)) throw FileAlreadyExistsException(to.path)
        Files.move(from.toPath(), to.toPath())
        val after = info(to)
        if (before.isDirectory != after.isDirectory || before.isRegularFile && after.size() != before.size()) throw IOException(to.path)
        return after.key()
    }

    private fun RandomAccessFile.line(text: String) {
        write((text + "\n").toByteArray())
        fd.sync()
    }

    /** The journal stays in private storage. Write each intent before moving, so a kill between the two is recoverable. */
    suspend fun execute(rows: List<Row>, journal: File, before: (Move) -> Unit = {}): Done = withContext(Dispatchers.IO) {
        require(rows.none { it.problem != null || !allowed(it.name) })
        val first = mutableListOf<Move>()
        val targets = mutableListOf<File>()
        val done = mutableListOf<Move>()
        if (!journal.createNewFile()) throw FileAlreadyExistsException(journal.path)
        try {
            for (row in rows) {
                currentCoroutineContext().ensureActive()
                if (row.unchanged) continue
                val source = row.file.absoluteFile
                val temp = source.resolveSibling(".larchik-" + UUID.randomUUID() + ".part")
                first += Move(source, temp, info(source).key())
                targets += source.resolveSibling(row.name)
            }
            RandomAccessFile(journal, "rw").use { log ->
                suspend fun perform(step: Move) {
                    currentCoroutineContext().ensureActive()
                    log.line(listOf(step.from.path, step.to.path, step.key).joinToString("\t") { RustCore.escape(it) })
                    before(step)
                    currentCoroutineContext().ensureActive()
                    val actual = move(step.from, step.to, step.key)
                    done += step.copy(key = actual)
                    log.line("+$actual")
                }
                first.forEach { perform(it) }
                targets.forEachIndexed { i, target -> perform(Move(done[i].to, target, done[i].key)) }
                log.line("=")
            }
            Done(journal, done, true)
        } catch (e: IOException) { Done(journal, done, false, e) }
    }

    // Moving back to the temporary name can round the time again on a card.
    private fun MutableList<Move>.back(actual: String, at: Map<File, Int>) {
        val step = removeAt(lastIndex)
        val i = at[step.from] ?: return
        if (i < size) this[i] = this[i].copy(key = actual.ifEmpty { step.key })
    }

    suspend fun read(journal: File): Done = withContext(Dispatchers.IO) {
        val moves = mutableListOf<Move>()
        val at = hashMapOf<File, Int>()
        val skipped = mutableListOf<Move>()
        fun restore() {
            while (skipped.isNotEmpty()) {
                ensureActive()
                val step = skipped.removeAt(skipped.lastIndex)
                at[step.to] = moves.size
                moves += step
            }
        }
        var complete = false
        var confirmed = false
        val text = journal.readText()
        for (line in text.substringBeforeLast('\n', "").lineSequence()) {
            currentCoroutineContext().ensureActive()
            if (line.isEmpty()) continue
            confirmed = line.startsWith('+')
            if ((confirmed || line.startsWith('-')) && moves.isEmpty()) throw IOException(journal.path)
            when {
                line == "=" -> complete = true
                line == "<" -> { restore(); complete = false }
                line.startsWith('>') -> {
                    val count = line.drop(1).toIntOrNull()?.takeIf { it in 1..moves.size } ?: throw IOException(journal.path)
                    repeat(count) { ensureActive(); skipped += moves.removeAt(moves.lastIndex) }
                }
                confirmed -> moves[moves.lastIndex] = moves.last().copy(key = line.drop(1))
                line.startsWith('-') -> { moves.back(line.drop(1), at); complete = false }
                else -> {
                    val fields = line.split('\t').map(RustCore::unescape)
                    if (fields.size != 3) throw IOException(journal.path)
                    // Older journals put the inode before the size and time.
                    val key = fields[2]
                    moves += Move(File(fields[0]), File(fields[1]), if (key.count { it == '/' } == 2) "old/" + key.substringAfter('/') else key)
                    at[moves.last().to] = moves.lastIndex
                }
            }
        }
        // The last intent may be unwritten on disk, or already undone before the "-" reached the journal.
        val last = moves.lastOrNull()
        if (!complete && !confirmed && last != null && Files.exists(last.from.toPath(), NOFOLLOW_LINKS) && info(last.from).matches(last.key) &&
            (!Files.exists(last.to.toPath(), NOFOLLOW_LINKS) || !info(last.to).matches(last.key)))
            moves.back(last.key, at)
        restore()
        Done(journal, moves, complete)
    }

    suspend fun undo(done: Done, mounted: (File) -> Boolean = { true }, before: (Move) -> Unit = {}): Done = withContext(Dispatchers.IO) {
        val journal = done.journal
        val left = done.moves.toMutableList()
        val at = hashMapOf<File, Int>()
        val links = hashMapOf<String, MutableList<String>>()
        left.forEachIndexed { i, move ->
            ensureActive()
            at[move.to] = i
            val from = move.from.path.storageKey()
            val to = move.to.path.storageKey()
            links.getOrPut(from) { mutableListOf() } += to
            links.getOrPut(to) { mutableListOf() } += from
        }
        val blocked = hashSetOf<String>()
        val lost = hashSetOf<File>()
        val skipped = mutableListOf<Move>()
        var error: IOException? = null
        try {
            RandomAccessFile(journal, "rw").use { log ->
                var end = log.length()
                while (end > 0) {
                    currentCoroutineContext().ensureActive()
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
                        if (line.startsWith('-')) intents-- else if ('\t' in line) intents++
                    }
                }
                if (intents == left.size + 1) log.line("-")
                else if (intents != left.size) throw IOException(journal.path)
                log.line("<")
                var skip = 0
                while (left.isNotEmpty()) {
                    ensureActive()
                    val step = left.last()
                    if (blocked.isNotEmpty() && generateSequence(step.to) { it.parentFile }.any { it.path.storageKey() in blocked }) {
                        skipped += left.removeAt(left.lastIndex)
                        skip++
                        continue
                    }
                    // Point the journal at the next move before touching the file. A new pass retries the skipped moves.
                    if (skip > 0) { log.line(">$skip"); skip = 0 }
                    val actual = try {
                        before(step)
                        ensureActive()
                        // Under a hidden name in a folder that is gone, the file may have moved together with the folder: its only record stays.
                        val gone = Files.notExists(step.to.toPath(), NOFOLLOW_LINKS) && mounted(step.to) &&
                            (step.to in lost || !Disk.reserved(step.to.name) || step.to.parentFile!!.isDirectory)
                        if (gone) lost += step.from
                        if (gone) step.key
                        else move(step.to, step.from, step.key)
                    } catch (e: IOException) {
                        if (error == null) error = e
                        // A swap or chain must stop together, even on case-insensitive storage.
                        val todo = mutableListOf(step.to.path.storageKey())
                        while (todo.isNotEmpty()) {
                            ensureActive()
                            val path = todo.removeAt(todo.lastIndex)
                            if (blocked.add(path)) todo += links[path].orEmpty()
                        }
                        continue
                    }
                    left.back(actual, at)
                    log.line("-$actual")
                }
            }
        } catch (e: IOException) { error = e }
        Done(journal, left + skipped.asReversed(), error == null, error)
    }
}
