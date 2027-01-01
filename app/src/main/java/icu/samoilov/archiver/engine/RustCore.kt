package icu.samoilov.archiver.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import icu.samoilov.archiver.Storage
import icu.samoilov.archiver.Revision
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.nio.file.Files
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Talks to the program in `core/`: its `proto.rs` describes the lines and the exit codes. */
class RustCore(private val program: Program, private val languages: () -> List<String>) {

    /** @return null when the file is not for this core, or is too damaged for it. */
    suspend fun open(source: File, password: String?, encoding: NameEncoding?): Archive? {
        val stored = mutableListOf<Stored>()
        var version: String? = null
        val result = run(listOf("list", source.path), password) { fields ->
            when (fields[0]) {
                "V" -> version = fields[1]
                "E" -> stored += Stored(fields)
                "K" -> stored.last().zipKey = fields[1]
            }
            if (stored.size > MOST) throw TooManyFiles()
        }
        when (result.code) {
            DONE, PARTLY -> {}
            PASSWORD -> throw PasswordNeeded(password != null)
            else -> return null
        }
        return withContext(Dispatchers.Default) {
            val open = stored.filter { it.raw && NameDetector.isRaw(it.name) }.map { it.name }
            // A lone backslash is no letter, and any encoding reads it the same.
            val choice = open.any { name -> name.any { it.code >= RAW_LETTERS } }
            val names = if (choice) encoding ?: NameDetector.detect(open, languages()) else null
            Archive(source, stored.map { it.entry(names) }, names, password, damaged = result.code == PARTLY, Archive.Core.Rust, NameDetector.samples(open), version)
        }
    }

    /** @param flat all into [target] itself, without folders */
    suspend fun extract(archive: Archive, target: File, paths: List<String>, flat: Boolean = false, progress: (Step) -> Unit) {
        val picked = paths.toSet()
        val wanted = archive.entries.filter { (picked.isEmpty() || it.path.within(picked)) && !(flat && it.isFolder) }
        val names = wanted.map { it.path }.let { all -> if (flat) Storage.apart(all.map(Storage::safe)) else all }
        val size = wanted.sumOf { it.size ?: 0 }
        val problems = mutableListOf<String>()
        var links = false
        val result = run(listOf("extract", archive.file.path, target.path), archive.password, wanted.zip(names) { entry, name -> "${entry.index}\t${escape(name)}" }) { fields ->
            when (fields[0]) {
                "P" -> progress(step(fields, size))
                "X" -> problems += fields[1]
                "L" -> links = true
            }
        }
        when (result.code) {
            DONE -> {}
            PASSWORD -> throw PasswordNeeded(archive.password != null)
            else -> throw error(result, problems, onlyLinks = links && problems.isEmpty())
        }
    }

    suspend fun test(archive: Archive, progress: (Step) -> Unit): List<String> {
        val size = archive.entries.sumOf { it.size ?: 0 }
        val problems = mutableListOf<String>()
        val result = run(listOf("test", archive.file.path), archive.password, archive.entries.map { "${it.index}\t${escape(it.path)}" }) { fields ->
            if (fields[0] == "P") progress(step(fields, size)) else if (fields[0] == "X") problems += fields[1]
        }
        return when (result.code) {
            DONE -> emptyList()
            PASSWORD -> throw PasswordNeeded(archive.password != null)
            else -> problems.distinct().ifEmpty { listOf(error(result, problems, false).message!!) }
        }
    }

    suspend fun revise(revision: Revision, target: File, progress: (Step) -> Unit) = withContext(Dispatchers.IO) {
        revision.reason?.let { throw Revision.Refused(it) }
        val version = revision.archive.zipVersion ?: throw Revision.Refused(Revision.Reason.Format)
        val lines = mutableListOf("version\t$version")
        val names = mutableListOf<String>()
        for (row in revision.rows) {
            currentCoroutineContext().ensureActive()
            lines += when (row.state) {
                Revision.State.Removed -> continue
                Revision.State.Same -> "keep\t${row.entry.index}\t${checkNotNull(row.entry.zipKey)}"
                else -> "add\t${escape(row.checkedSource().path)}\t${escape(row.entry.path)}"
            }
            names += row.entry.path
        }
        var bad: String? = null
        val problems = mutableListOf<String>()
        // A killed process cannot clean up its own work.
        val part = Files.createTempDirectory(target.absoluteFile.parentFile!!.toPath(), ".larchik-").toFile()
        val copy = part.resolve("copy.zip")
        try {
            val result = run(listOf("revise", revision.archive.file.absolutePath, copy.path), null, lines) { fields ->
                when (fields[0]) {
                    "P" -> progress(step(fields))
                    "B" -> bad = names.getOrNull(fields[1].toInt())
                    "X" -> problems += fields[1]
                }
            }
            // The core first sees the files after we have sent the whole list.
            for (row in revision.rows) {
                ensureActive()
                if (row.source != null) row.checkedSource()
            }
            Revision.Reason.entries.find { it.code == result.code }?.let { throw Revision.Refused(it, bad) }
            if (result.code != DONE) throw error(result, problems, false)
            currentCoroutineContext().ensureActive()
            Files.move(copy.toPath(), target.toPath())
            Unit
        } finally { part.deleteRecursively() }
    }

    suspend fun create(target: File, sources: List<File>, level: Int, password: String?, piece: Long = 0, progress: (Step) -> Unit) {
        val problems = mutableListOf<String>()
        var done = false
        try {
            val result = run(listOf("create", target.path, "$level", "$piece"), password, sources.map { escape(it.path) }) { fields ->
                if (fields[0] == "P") progress(step(fields)) else if (fields[0] == "X") problems += fields[1]
            }
            if (result.code != DONE) throw error(result, problems, false)
            done = true
        } finally {
            if (!done) target.delete()
        }
    }

    /** Looks for [query] in [files], in documents and in archives. Passwords are not asked for. */
    suspend fun grep(query: String, files: List<File>, limit: Int, onLine: (Grep.Line) -> Unit) {
        val names = HashMap<String, String>()
        val result = run(listOf("grep", "$limit"), query, files.map { escape(it.path) }) { fields ->
            Grep.line(fields) { raw -> names.getOrPut(raw) { if (NameDetector.isRaw(raw)) NameDetector.detect(listOf(raw), languages())?.decode(NameDetector.bytes(raw)) ?: raw else raw } }?.let(onLine)
        }
        if (result.code != DONE && result.code != PARTLY) throw error(result, emptyList(), false)
    }

    /** @return null when [file] is no text */
    suspend fun log(file: File, old: File?, progress: (Int) -> Unit): LogSummary? {
        val reader = LogSummary.Reader()
        val result = run(listOfNotNull("logs", file.path, old?.path), null) { fields -> if (fields[0] == "P") progress(fields[1].toInt()) else reader.add(fields) }
        return when (result.code) { DONE -> reader.done(); UNKNOWN -> null; else -> throw error(result, emptyList(), false) }
    }

    suspend fun protect(target: File, files: List<File>, percent: Int, progress: (Int) -> Unit) {
        val problems = mutableListOf<String>()
        // This one has no line for a password.
        val result = program.run(listOf("protect", target.path, "$percent"), files.joinToString("\n", postfix = "\n") { escape(it.path) }) { line, _ ->
            val fields = line.split('\t').map(::unescape)
            if (fields[0] == "P") progress(fields[1].toInt()) else if (fields[0] == "X") problems += fields[1]
        }
        if (result.code != DONE) throw error(result, problems, false)
    }

    /** @param into where to write what can be mended, or null only to look */
    suspend fun mending(file: File, into: File?, progress: (Int) -> Unit): Mending.State {
        val reader = Mending.Reader()
        val result = run(if (into == null) listOf("inspect", file.path) else listOf("repair", file.path, into.path), null) { fields -> if (fields[0] == "P") progress(fields[1].toInt()) else reader.add(fields) }
        val state = reader.done()
        if (result.code != DONE && result.code != PARTLY) throw error(result, state.problems, false)
        return state
    }

    suspend fun carve(file: File, into: File, progress: (Int) -> Unit): Pair<List<Mending.Piece>, List<String>> {
        val found = mutableListOf<Mending.Piece>()
        val problems = mutableListOf<String>()
        val result = run(listOf("carve", file.path, into.path), null) { fields ->
            when (fields[0]) {
                "P" -> progress(fields[1].toInt())
                "X" -> problems += fields[1]
                "C" -> found += Mending.piece(fields) { raw -> if (NameDetector.isRaw(raw)) NameDetector.detect(listOf(raw), languages())?.decode(NameDetector.bytes(raw)) ?: raw else raw }
            }
        }
        if (result.code != DONE && result.code != PARTLY) throw error(result, problems, false)
        return found to problems
    }

    private fun error(result: Program.Exit, problems: List<String>, onlyLinks: Boolean): ArchiveError {
        val unique = problems.distinct()
        val text = unique.take(5).joinToString("\n").ifEmpty { result.errors.lines().firstOrNull { it.isNotBlank() } ?: "core: ${result.code}" }
        return ArchiveError(text, onlyLinks).also { it.more = (unique.size - 5).coerceAtLeast(0) }
    }

    /** The password goes with the input: the arguments of a program are easier to see. */
    private suspend fun run(args: List<String>, password: String?, lines: List<String> = emptyList(), onLine: (List<String>) -> Unit): Program.Exit =
        program.run(args, (listOf(escape(password.orEmpty())) + lines).joinToString("\n", postfix = "\n")) { line, _ ->
            onLine(line.split('\t').map(::unescape))
        }

    /** An entry as the archive holds it, before anyone knows what its name says. */
    internal class Stored(fields: List<String>) {
        private val index = fields[1].toInt()
        private val folder = fields[2] == "d"
        private val size = if (fields[2] == "f") fields[3].toLongOrNull() else null
        private val packed = fields[4].toLongOrNull()
        private val time = fields[5].toLongOrNull()
        private val encrypted = fields[6] == "1"
        private val crc = fields[7].ifEmpty { null }
        // There are a few methods and a lot of files.
        private val method = fields[8].ifEmpty { null }?.intern()
        val raw = fields[9] == "r"
        val name = fields[10]
        var zipKey: String? = null

        fun entry(names: NameEncoding?): Entry {
            val text = if (raw && NameDetector.isRaw(name)) (names ?: NameEncoding.Utf8).decode(NameDetector.bytes(name)) ?: name else name
            // Some Windows programs write backslashes. Phone storage takes none in a name, so nothing is lost.
            val path = text.replace('\\', '/').split('/').filter { it.isNotEmpty() && it != "." }.joinToString("/")
            val modified = time?.takeIf { it > 0 }?.let { DATE.format(Instant.ofEpochSecond(it).atZone(ZoneId.systemDefault())) }?.takeIf { it != NO_DATE }
            return Entry(path, folder, size, modified, encrypted, index, packed, method, crc, zipKey)
        }
    }

    companion object {
        private const val DONE = 0
        private const val PARTLY = 1
        private const val PASSWORD = 2
        private const val UNKNOWN = 3
        const val MOST = 300_000
        private const val RAW_LETTERS = 0x2880
        /** What ZIP holds when there is no date. */
        private const val NO_DATE = "1980-01-01 00:00"
        private val DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

        internal fun step(fields: List<String>, size: Long? = null) = Step(fields[1].toInt(), fields[2].toLong(), fields[3].toLongOrNull() ?: size)

        internal fun escape(text: String) = text.replace("\\", "\\\\").replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t")

        internal fun unescape(text: String): String {
            if ('\\' !in text) return text
            val out = StringBuilder()
            var i = 0
            while (i < text.length) {
                val c = text[i++]
                if (c != '\\' || i == text.length) { out.append(c); continue }
                out.append(when (val next = text[i++]) { 'n' -> '\n'; 'r' -> '\r'; 't' -> '\t'; else -> next })
            }
            return out.toString()
        }
    }
}
