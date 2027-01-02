package icu.samoilov.archiver.engine

import icu.samoilov.archiver.Disk.fill
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.Normalizer

/** @property code see core/src/safe/mod.rs. 0 when there is no program to open a safe with */
class SafeError(val code: Int, text: String) : ArchiveError(text)

/**
 * A safe that is open.
 * @property key opens it like the password does, so it is only ever kept in memory
 * @property number grows with every change, @property mark tells two safes of the same number apart
 * @property snapshot 0 for what is in the safe now
 */
data class SafeState(val key: String, val id: String, val number: Long, val mark: String, val snapshot: Snapshot? = null) {
    /** Never the key, wherever it may be written. */
    override fun toString() = "safe $id, $number"
    data class Snapshot(val number: Long, val made: Long, val files: Long, val bytes: Long, val missed: Long, val label: String)
    class Info(val size: Long, val free: Long, val files: Long, val bytes: Long)
    /** @property sign + new, - gone, * other content */
    class Change(val sign: Char, val folder: Boolean, val path: String)
    /** @property warnings nothing is lost, but something is not as it should be */
    class Outcome(val state: SafeState, val added: Int, val snapshot: Snapshot?, val problems: List<String>, val warnings: List<String>)
}

/** Talks to the program of the addon "Safe". Its lines and codes are described in core/src/safe/mod.rs. */
class SafeCore(private val cache: File, private val engine: () -> File?) {
    /** @param onLine gets what is not common to all the commands */
    private suspend fun run(args: List<String>, secret: String, lines: List<String> = emptyList(), before: SafeState? = null, progress: (Step) -> Unit = {}, onLine: (List<String>) -> Unit = {}): SafeState.Outcome {
        val program = Program(engine() ?: throw SafeError(0, "no addon"), cache)
        var key = before?.key
        var state = before
        var added = 0
        var snapshot: SafeState.Snapshot? = null
        val problems = mutableListOf<String>()
        val warnings = mutableListOf<String>()
        val result = program.run(args, (listOf(secret) + lines).joinToString("\n", postfix = "\n")) { line, _ ->
            val fields = line.split('\t').map(RustCore::unescape)
            when (fields[0]) {
                "K" -> key = fields[1]
                "S" -> state = SafeState(checkNotNull(key), fields[1], fields[2].toLong(), fields[3], before?.snapshot)
                "P" -> progress(RustCore.step(fields))
                "A" -> added++
                "N" -> { snapshot = snapshot(fields); onLine(fields) }
                "X" -> problems += fields[1]
                "W" -> warnings += fields[1]
                else -> onLine(fields)
            }
        }
        when (result.code) {
            0, 1 -> {}
            2 -> throw PasswordNeeded(true)
            else -> throw SafeError(result.code, problems.distinct().take(5).joinToString("\n").ifEmpty { "safe: ${result.code}" })
        }
        return SafeState.Outcome(checkNotNull(state), added, snapshot, problems, warnings)
    }

    private suspend fun run(command: String, file: File, state: SafeState, lines: List<String> = emptyList(), vararg args: String, progress: (Step) -> Unit = {}, onLine: (List<String>) -> Unit = {}) =
        // The number refuses a file somebody has put an older copy in place of.
        run(listOf("safe-$command", file.path) + args, "${state.key}\t${state.number}\t${state.mark}", lines, state, progress, onLine)

    private fun snapshot(fields: List<String>) = SafeState.Snapshot(fields[1].toLong(), fields[2].toLong(), fields[3].toLong(), fields[4].toLong(), fields[5].toLong(), fields[6])

    /** The same letters typed on another keyboard may be other characters. */
    private fun typed(password: String) = RustCore.escape(Normalizer.normalize(password, Normalizer.Form.NFC))

    suspend fun create(file: File, password: String) = run(listOf("safe-create", file.path), typed(password)).state

    suspend fun unlock(file: File, password: String?): SafeState {
        if (password.isNullOrEmpty()) throw PasswordNeeded(false)
        return run(listOf("safe-open", file.path), typed(password)).state
    }

    /** To the state before the newest, when the newest is damaged. */
    suspend fun back(file: File, password: String) = run(listOf("safe-back", file.path, "password"), typed(password))

    suspend fun open(file: File, password: String?): Archive = list(file, unlock(file, password))

    suspend fun list(file: File, state: SafeState): Archive {
        val entries = mutableListOf<Entry>()
        val done = run("list", file, state, args = arrayOf("${state.snapshot?.number ?: 0}")) { fields ->
            if (fields[0] == "E") entries += RustCore.Stored(fields).entry(null)
            if (entries.size > RustCore.MOST) throw TooManyFiles()
        }
        return Archive(file, entries, null, state.key, damaged = done.problems.isNotEmpty(), Archive.Core.Safe, safe = state)
    }

    suspend fun extract(archive: Archive, target: File, paths: List<String>, flat: Boolean, progress: (Step) -> Unit) = withContext(Dispatchers.Default) {
        val state = checkNotNull(archive.safe)
        val pairs = if (flat) archive.files(paths).map { it.path }.let { it zip icu.samoilov.archiver.Storage.apart(it.map(icu.samoilov.archiver.Storage::safe)) }
        else paths.ifEmpty { archive.entries.map { it.path }.filter { '/' !in it } }.toSet().let { picked ->
            // A folder comes with all that is in it.
            picked.filter { '/' !in it || !it.substringBeforeLast('/').within(picked) }.map { it to it }
        }
        target.mkdirs()
        val done = run("extract", archive.file, state, pairs.map { (from, to) -> "${RustCore.escape(from)}\t${RustCore.escape(to)}" }, target.path, "${state.snapshot?.number ?: 0}", progress = progress)
        if (done.problems.isNotEmpty()) throw ArchiveError(done.problems.distinct().take(5).joinToString("\n"))
    }

    suspend fun add(file: File, state: SafeState, folder: String, sources: List<File>, progress: (Step) -> Unit) =
        run("add", file, state, listOf(RustCore.escape(folder)) + sources.map { RustCore.escape(it.path) }, progress = progress)
    suspend fun makeFolder(file: File, state: SafeState, path: String) = run("folder", file, state, listOf(RustCore.escape(path)))
    suspend fun move(file: File, state: SafeState, from: String, to: String) = run("move", file, state, listOf("${RustCore.escape(from)}\t${RustCore.escape(to)}"))
    suspend fun remove(file: File, state: SafeState, paths: List<String>) = run("remove", file, state, paths.map(RustCore::escape))
    suspend fun snapshot(file: File, state: SafeState, label: String, folder: File, progress: (Step) -> Unit) =
        run("snapshot", file, state, listOf(RustCore.escape(label), RustCore.escape(folder.path)), progress = progress)
    suspend fun forget(file: File, state: SafeState, snapshot: Long) = run("forget", file, state, args = arrayOf("$snapshot"))
    suspend fun verify(file: File, state: SafeState, progress: (Step) -> Unit) = run("verify", file, state, progress = progress)
    suspend fun compact(file: File, state: SafeState, progress: (Step) -> Unit) = run("compact", file, state, progress = progress)
    suspend fun trim(file: File, state: SafeState) = run("trim", file, state)
    /** @param all makes a new key too and writes everything again: then old copies of the file and the old password open only what was there */
    suspend fun password(file: File, old: String, new: String, all: Boolean, progress: (Step) -> Unit) =
        run(listOf("safe-password", file.path, if (all) "all" else "key"), typed(old), listOf(typed(new)), progress = progress)

    suspend fun info(file: File, state: SafeState): SafeState.Info {
        var info: SafeState.Info? = null
        run("info", file, state) { if (it[0] == "I") info = SafeState.Info(it[1].toLong(), it[2].toLong(), it[3].toLong(), it[4].toLong()) }
        return checkNotNull(info)
    }

    suspend fun snapshots(file: File, state: SafeState): List<SafeState.Snapshot> {
        val all = mutableListOf<SafeState.Snapshot>()
        run("snapshots", file, state) { if (it[0] == "N") all += snapshot(it) }
        return all.sortedByDescending { it.number }
    }

    suspend fun changes(file: File, state: SafeState, old: Long, new: Long): List<SafeState.Change> {
        val all = mutableListOf<SafeState.Change>()
        run("diff", file, state, args = arrayOf("$old", "$new")) { if (it[0] == "D" && all.size < RustCore.MOST) all += SafeState.Change(it[1][0], it[2] == "d", it[5]) }
        return all
    }

    companion object {
        const val EXTENSION = "larchik"
        private val MAGIC = byteArrayOf(0x4C, 0x41, 0x52, 0x43, 0x48, 0x49, 0x4B, 0x1A)
        fun owns(file: File) = try { file.inputStream().use { input -> ByteArray(MAGIC.size).let { input.fill(it) == it.size && it.contentEquals(MAGIC) } } } catch (_: java.io.IOException) { false }
    }
}
