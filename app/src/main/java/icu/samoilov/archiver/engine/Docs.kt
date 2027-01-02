package icu.samoilov.archiver.engine

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/** Pages start at 1. The caller supplies a fresh temporary target for each operation. */
class Docs(private val program: Program) {
    constructor(programs: File, cache: File) : this(Program(File(programs, "libdocs.so"), cache))

    data class Page(val width: Double, val height: Double, val rotation: Int)
    data class Info(val pages: List<Page>, val signed: Boolean, val form: Boolean, val outline: Boolean, val attachments: Boolean)
    data class Pick(val source: File, val page: Int, val turn: Int = 0)
    /** Fractions of the visible page, measured from the top left after rotation. */
    data class Stamp(val page: Int, val x: Double, val y: Double, val width: Double, val height: Double, val file: File)

    suspend fun info(source: File): Info {
        val pages = mutableListOf<Page>()
        var count = 0
        var info: Info? = null
        run(listOf("info", source.absolutePath), "") { f ->
            when (f[0]) {
                "I" -> {
                    count = f[1].toInt()
                    info = Info(pages, f[2] == "1", f[3] == "1", f[4] == "1", f[5] == "1")
                }
                "E" -> pages += Page(f[1].toDouble(), f[2].toDouble(), f[3].toInt())
            }
        }
        return info?.takeIf { count > 0 && count == pages.size } ?: throw ArchiveError("PDF")
    }

    /** @property page 0 when it leads nowhere. @property down how far down the page, as a fraction */
    data class Heading(val depth: Int, val page: Int, val down: Float, val title: String)

    suspend fun outline(source: File): List<Heading> {
        val headings = mutableListOf<Heading>()
        run(listOf("outline", source.absolutePath), "") { f ->
            if (f[0] == "O") headings += Heading(f[1].toInt(), f[2].toInt(), f[3].toFloat(), RustCore.unescape(f[4]))
        }
        return headings
    }

    /** A PNG whose longer side is [side] pixels. The program reads nothing the drawing points to. */
    suspend fun svg(source: File, target: File, side: Int) =
        write(listOf("svg", source.absolutePath), target, emptyList<Unit>(), {}, listOf(side.toString())) { "" }

    suspend fun build(target: File, pages: List<Pick>, progress: (Step) -> Unit = {}) =
        write(listOf("build"), target, pages, progress) { "${RustCore.escape(it.source.absolutePath)}\t${it.page}\t${it.turn}" }

    suspend fun stamp(source: File, target: File, stamps: List<Stamp>, progress: (Step) -> Unit = {}) =
        write(listOf("stamp", source.absolutePath), target, stamps, progress) {
            "${it.page}\t${it.x}\t${it.y}\t${it.width}\t${it.height}\t${RustCore.escape(it.file.absolutePath)}"
        }

    private suspend fun <T> write(args: List<String>, target: File, items: List<T>, progress: (Step) -> Unit, after: List<String> = emptyList(), line: (T) -> String) {
        var fresh = false
        try {
            withContext(Dispatchers.IO) {
                fresh = Files.notExists(target.toPath(), LinkOption.NOFOLLOW_LINKS)
                if (!fresh) throw ArchiveError(target.name)
                val input = items.joinToString("\n") { ensureActive(); line(it) }
                run(args + target.absolutePath + after, input) { f ->
                    if (f[0] == "P") progress(Step(f[1].toInt(), f[2].toLong(), f[3].toLong()))
                }
            }
        } catch (e: Throwable) {
            if (fresh) withContext(NonCancellable + Dispatchers.IO) { target.delete() }
            throw e
        }
    }

    private suspend fun run(args: List<String>, input: String, consume: (List<String>) -> Unit) {
        var problem: String? = null
        val context = currentCoroutineContext()
        val result = program.run(args, input) { line, _ ->
            context.ensureActive()
            val fields = line.split('\t')
            if (fields[0] == "X") problem = RustCore.unescape(fields[1]) else consume(fields)
        }
        when (result.code) {
            0 -> {}
            2 -> throw PasswordNeeded(false)
            else -> throw ArchiveError(problem ?: result.errors.ifBlank { "PDF ${result.code}" })
        }
    }
}
