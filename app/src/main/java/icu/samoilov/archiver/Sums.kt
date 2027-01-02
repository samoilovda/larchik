package icu.samoilov.archiver

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.security.MessageDigest

internal suspend fun sha256(path: Path, buffer: ByteBuffer, ends: Boolean = false, progress: (Int) -> Unit = {}): ByteArray {
    val digest = MessageDigest.getInstance("SHA-256")
    Files.newByteChannel(path, NOFOLLOW_LINKS).use { input ->
        val last = input.size() - buffer.capacity()
        while (true) {
            currentCoroutineContext().ensureActive()
            buffer.clear()
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer.array(), 0, count)
            progress(count)
            if (ends && input.position() == buffer.capacity().toLong() && last > input.position()) input.position(last)
        }
    }
    return digest.digest()
}

object Sums {
    enum class State { Ok, Differs, Missing, Unreadable, Refused }
    data class Line(val name: String, val state: State, val number: Int)

    private val gnu = Regex("""(\\?)([a-fA-F0-9]{64}) [ *](.+)""")
    private val bsd = Regex("""SHA256 \((.+)\) = ([a-fA-F0-9]{64})""")
    private val drive = Regex("""^[A-Za-z]:""")

    private fun escaped(name: String) = name.replace("\\", "\\\\").replace("\n", "\\n").replace("\r", "\\r")

    private fun unescape(name: String): String? {
        val out = StringBuilder()
        var slash = false
        for (c in name) {
            if (slash) {
                out.append(when (c) { 'n' -> '\n'; 'r' -> '\r'; '\\' -> '\\'; else -> return null })
                slash = false
            } else if (c == '\\') slash = true else out.append(c)
        }
        return if (slash) null else out.toString()
    }

    private fun parse(text: String): Pair<String, String>? {
        gnu.matchEntire(text)?.let {
            val (slash, sum, name) = it.destructured
            return (if (slash.isEmpty()) name else unescape(name) ?: return null) to sum
        }
        return bsd.matchEntire(text)?.let { it.groupValues[1] to it.groupValues[2] }
    }

    private fun resolve(base: Path, name: String): Path? {
        if ('\u0000' in name || name.startsWith('/') || name.startsWith('\\') || drive.containsMatchIn(name) ||
            ".." in name.split('/', '\\')) return null
        var path = base
        for (part in name.split('/')) {
            path = path.resolve(part)
            if (Files.isSymbolicLink(path)) {
                // The same directory may have several absolute names (e.g. /var and /private/var).
                path = try { path.toRealPath() } catch (_: NoSuchFileException) { return null }
                if (!path.startsWith(base)) return null
            }
        }
        return path
    }

    private const val HEX = "0123456789abcdef"
    private fun hex(bytes: ByteArray) = buildString {
        for (b in bytes) { append(HEX[(b.toInt() and 255) shr 4]); append(HEX[b.toInt() and 15]) }
    }

    suspend fun create(files: List<File>, base: File, progress: (Long) -> Unit = {}): String = withContext(Dispatchers.IO) {
        val root = base.toPath().toRealPath()
        val buffer = ByteBuffer.allocate(64 * 1024)
        var done = 0L
        buildString {
            for (file in files) {
                currentCoroutineContext().ensureActive()
                val name = file.absoluteFile.relativeTo(base.absoluteFile).invariantSeparatorsPath
                val path = requireNotNull(resolve(root, name))
                if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) throw IOException(name)
                val sum = sha256(path, buffer) { done += it; progress(done) }
                val safe = escaped(name)
                if (name != safe) append('\\')
                append(hex(sum)).append("  ").appendLine(safe)
            }
        }
    }

    suspend fun write(part: File, files: List<File>, base: File, progress: (Long) -> Unit = {}) = withContext(Dispatchers.IO) {
        val text = create(files, base, progress)
        Files.newBufferedWriter(part.toPath(), CREATE_NEW).use { it.write(text) }
    }

    suspend fun check(sumFile: File, progress: (Long) -> Unit = {}): List<Line> = withContext(Dispatchers.IO) {
        val base = sumFile.absoluteFile.parentFile!!.toPath().toRealPath()
        val buffer = ByteBuffer.allocate(64 * 1024)
        var done = 0L
        val result = mutableListOf<Line>()
        sumFile.useLines { lines ->
            for ((i, line) in lines.withIndex()) {
                currentCoroutineContext().ensureActive()
                val text = if (i == 0) line.removePrefix("\uFEFF") else line
                if (text.isBlank() || text.trimStart().startsWith('#')) continue
                val pair = parse(text)
                val name = pair?.first ?: text
                val state = try {
                    val path = pair?.let { resolve(base, name) }
                    when {
                        path == null -> State.Refused
                        Files.notExists(path, NOFOLLOW_LINKS) -> State.Missing
                        !Files.isRegularFile(path, NOFOLLOW_LINKS) -> State.Unreadable
                        hex(sha256(path, buffer) { done += it; progress(done) }).equals(pair.second, true) -> State.Ok
                        else -> State.Differs
                    }
                } catch (_: NoSuchFileException) { State.Missing }
                catch (_: IOException) { State.Unreadable }
                catch (_: SecurityException) { State.Unreadable }
                result += Line(name, state, i + 1)
            }
        }
        result
    }
}
