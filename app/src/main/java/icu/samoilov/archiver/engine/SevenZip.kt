package icu.samoilov.archiver.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** Runs the official 7zz program for what [RustCore] does not read, and turns its output into Kotlin. */
class SevenZip(private val program: Program, private val cache: File, private val languages: () -> List<String>) {

    /** @param encoding what the user picked, or null to detect it. */
    suspend fun open(source: File, password: String?, encoding: NameEncoding? = null): Archive {
        val file = unwrapTar(source, password)
        val raw = list(file, password, if (encoding == null) RAW else table(encoding))
        if (encoding != null) return raw.copy(encoding = encoding)
        val found = withContext(Dispatchers.Default) { NameDetector.detect(raw.entries.map { it.path }, languages()) }
        return when {
            found != null -> list(file, password, table(found)).copy(encoding = found, samples = NameDetector.samples(raw.entries.map { it.path }))
            raw.entries.any { NameDetector.isRaw(it.path) } -> list(file, password, null)
            else -> raw
        }
    }

    /** Extracts [paths], or everything when it is empty, into [target]. */
    suspend fun extract(archive: Archive, target: File, paths: List<String> = emptyList(), progress: (Step) -> Unit) {
        val names = archive.encoding?.let { table(it) }
        // Thousands of paths do not fit into the arguments of a program.
        val many = if (paths.size > 100) withContext(Dispatchers.IO) { File.createTempFile("paths", null, cache).apply { writeText(paths.joinToString("\n")) } } else null
        val result = try { withNames(names) { switch ->
            run(listOf("x", "-y", "-aou", "-spd", "-o${target.path}") + switch + (if (many != null) listOf("-scsUTF-8", "-i@${many.path}") else emptyList()) + "--" + archive.file.path + (if (many != null) emptyList() else paths), archive.password, names, progress)
        } } finally { many?.delete() }
        // One damaged file is no proof of a wrong password when others came out with it.
        val locked = archive.files(paths).count { it.encrypted && it.size != 0L }
        result.orThrow(archive.password, blamesPassword = result.passwordProblem && result.lockedFiles.let { it == 0 || it >= locked })
        // 7-Zip calls it a success when it skips what it does not understand in the middle of an archive.
        if (result.warnings.isNotEmpty()) throw ArchiveError(result.warnings.joinToString("\n"))
    }

    suspend fun test(archive: Archive, progress: (Step) -> Unit): List<String> {
        val names = archive.encoding?.let { table(it) }
        val result = withNames(names) { switch -> run(listOf("t") + switch + "--" + archive.file.path, archive.password, names, progress) }
        val locked = archive.files(emptyList()).count { it.encrypted && it.size != 0L }
        return try {
            result.orThrow(archive.password, blamesPassword = result.passwordProblem && result.lockedFiles.let { it == 0 || it >= locked }, most = Int.MAX_VALUE)
            result.warnings
        } catch (e: ArchiveError) { e.message!!.lines() }
    }

    private suspend fun list(file: File, password: String?, names: String?): Archive {
        val result = withNames(names) { switch -> run(listOf("l", "-slt", "-ba") + switch + "--" + file.path, password, names) {} }
        val entries = Listing.parse(result.output)
        if (entries.size > RustCore.MOST) throw TooManyFiles()
        // A cut off zip still lists the files that are whole.
        if (entries.isEmpty() || result.passwordProblem) result.orThrow(password)
        return Archive(file, entries, null, password, damaged = result.code > 1, Archive.Core.SevenZip)
    }

    /** Zip and tar need a switch to apply [names] to everything. The rest reject it and use [names] where they can. */
    private suspend fun withNames(names: String?, run: suspend (switch: List<String>) -> Result): Result {
        if (names == null) return run(emptyList())
        val result = run(listOf("-mcp=99999"))
        return if ("E_INVALIDARG" in result.errors) run(emptyList()) else result
    }

    /** Null for UTF-8: 7zz reads that without help. */
    private suspend fun table(encoding: NameEncoding): String? = withContext(Dispatchers.IO) {
        if (encoding == NameEncoding.Utf8) return@withContext null
        val file = File(cache, "names/${encoding.name}.table")
        if (file.length() != 0x20000L) {
            file.parentFile!!.mkdirs()
            val part = File(file.path + ".part")
            encoding.writeTable(part)
            part.renameTo(file)
        }
        file.path
    }

    /** A tar.Z opens as an archive of one tar. People mean the files inside, so go there. */
    private suspend fun unwrapTar(source: File, password: String?): File {
        if (!TAR_NAME.containsMatchIn(source.name)) return source
        val dir = File(cache, "tar/$session/${source.path.hashCode()}-${source.length()}-${source.lastModified()}")
        dir.listFiles()?.singleOrNull()?.let { return it }
        cache.resolve("tar").deleteRecursively()
        try {
            run(listOf("x", "-y", "-o${dir.path}", "--", source.path), password, null) {}.orThrow(password)
        } catch (e: Exception) {
            dir.deleteRecursively()
            throw e
        }
        return dir.listFiles()?.singleOrNull() ?: source
    }

    private class Result(val code: Int, val output: String, val errors: String) {
        val passwordProblem get() = "Wrong password" in errors || "encrypted archive" in errors
        /** How many files the password did not open, as 7-Zip sees it. */
        val lockedFiles get() = errors.lineSequence().filter { LOCKED_FILE.containsMatchIn(it) }.distinct().count()
        val warnings get() = output.lines().dropWhile { it.trim() != "WARNINGS:" }.drop(1).takeWhile { it.isNotBlank() && " = " !in it }.map { it.trim() }

        fun orThrow(password: String?, blamesPassword: Boolean = passwordProblem, most: Int = 5) {
            // 1 is a warning: the work is done.
            if (code <= 1) return
            if (blamesPassword) throw PasswordNeeded(password != null)
            // What is wrong with one file goes to errors, what is wrong with the archive to the output.
            val lines = errors.lines() + output.lines().dropWhile { it.trim() != "ERRORS:" }.drop(1).takeWhile { it.isNotBlank() }
            val problems = lines.map { it.removePrefix("ERROR: ").trim() }.filter { it.isNotEmpty() && it != "ERRORS:" && " = " !in it }.distinct()
            throw ArchiveError(problems.take(most).joinToString("\n").ifEmpty { "7-Zip: $code" },
                onlyLinks = problems.isNotEmpty() && problems.all { it.startsWith("Cannot create symbolic link") || it.startsWith("Cannot create hard link") }).also { it.more = (problems.size - most).coerceAtLeast(0) }
        }
    }

    private suspend fun run(args: List<String>, password: String?, names: String?, progress: (Step) -> Unit): Result {
        // Without a password 7zz would wait for one: an empty one makes it fail at once instead.
        val command = listOf(args.first(), "-sccUTF-8", "-bsp1", "-p${password.orEmpty()}") + args.drop(1)
        val output = StringBuilder()
        val exit = program.run(command, environment = if (names != null) mapOf("ARCHIVER_CODEPAGE" to names) else emptyMap()) { text, end ->
            // Progress is redrawn in place, results come as lines.
            if (end == '\n') output.append(text).append('\n') else PERCENT.find(text)?.let { progress(Step(it.groupValues[1].toInt())) }
        }
        return Result(exit.code, output.toString(), exit.errors)
    }

    private companion object {
        const val RAW = "raw"
        val TAR_NAME = Regex("""\.(tgz|tbz2?|txz|tzst|taz|tar\.(gz|bz2|xz|zst|lzma|z))$""", RegexOption.IGNORE_CASE)
        val LOCKED_FILE = Regex("""Wrong password\??\s*:""")
        /** What a killed app left half unpacked is not taken for whole by the next one. */
        val session = System.nanoTime()
        val PERCENT = Regex("""^\s*(\d{1,3})%""")
    }
}
