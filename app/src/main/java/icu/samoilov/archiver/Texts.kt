package icu.samoilov.archiver

import icu.samoilov.archiver.read.ReadError
import icu.samoilov.archiver.read.Reason
import icu.samoilov.archiver.read.lines
import icu.samoilov.archiver.read.isTable
import icu.samoilov.archiver.read.openBook
import icu.samoilov.archiver.read.openTable
import icu.samoilov.archiver.read.reads
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** The text of a file to compare with another: paragraphs of a document, rows of a table, lines of a text. */
internal object Texts {
    private const val MOST = 300_000
    private const val LETTERS = 24 shl 20

    fun has(name: String) = reads(name) || Preview.isText(name)

    suspend fun lines(file: File, languages: List<String>): List<Diff.Line> {
        var letters = 0
        val lines = mutableListOf<Diff.Line>()
        fun add(line: Diff.Line) {
            letters += line.text.length
            if (letters > LETTERS || lines.size >= MOST) throw ReadError(Reason.LARGE)
            lines += line
        }
        when {
            // The marks of Markdown are part of the text when it is being written.
            Preview.isText(file.name) -> withContext(Dispatchers.IO) {
                if (file.length() > LETTERS) throw ReadError(Reason.LARGE)
                Preview.text(Preview.bytes(file, most = LETTERS), languages).lines.let { if (it.lastOrNull() == "") it.dropLast(1) else it }.forEachIndexed { i, line -> add(Diff.Line(line, "${i + 1}")) }
            }
            isTable(file.name) -> openTable(file).use { table ->
                for ((sheet, name) in table.sheets.withIndex()) {
                    if (table.sheets.size > 1) add(Diff.Line(name, loose = true))
                    var number = 0
                    table.rows(sheet).collect { row ->
                        number++
                        val text = row.dropLastWhile { it.isBlank() }.joinToString(" │ ")
                        if (text.isNotEmpty()) add(Diff.Line(text, if (table.sheets.size > 1) "$name · $number" else "$number", loose = true))
                    }
                }
            }
            else -> openBook(file).use { book -> for (line in book.lines()) add(Diff.Line(line, loose = true)) }
        }
        return lines
    }
}
