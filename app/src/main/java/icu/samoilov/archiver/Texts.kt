package icu.samoilov.archiver

import icu.samoilov.archiver.read.ReadError
import icu.samoilov.archiver.read.Reason
import icu.samoilov.archiver.read.Spot
import icu.samoilov.archiver.read.isTable
import icu.samoilov.archiver.read.openTable
import icu.samoilov.archiver.read.reads
import icu.samoilov.archiver.read.wording
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** The text of a file to compare with another: paragraphs of a document, rows of a table, lines of a text. */
internal object Texts {
    private const val MOST = 300_000
    private const val LETTERS = 24 shl 20

    /** @property pending corrections nobody has taken or refused yet. @property broken some letters could not be read */
    class Found(val lines: List<Diff.Line>, val pending: Boolean) {
        val broken = lines.any { '\uFFFD' in it.text }
    }

    fun has(name: String) = reads(name) || plain(name)
    /** The marks of Markdown are part of the text when it is being written. */
    fun plain(name: String) = Preview.isText(name) || name.endsWith(".markdown", true)

    /** @param exact spaces count: both are plain texts. @param words what to call a place outside the body */
    suspend fun read(file: File, languages: List<String>, exact: Boolean, words: (Spot) -> String = { "" }): Found {
        var letters = 0
        var pending = false
        val lines = mutableListOf<Diff.Line>()
        fun add(text: String, where: String = "") {
            letters += text.length
            if (letters > LETTERS || lines.size >= MOST) throw ReadError(Reason.LARGE)
            lines += Diff.Line(text, where, !exact)
        }
        when {
            plain(file.name) -> withContext(Dispatchers.IO) {
                if (file.length() > LETTERS) throw ReadError(Reason.LARGE)
                Preview.text(Preview.bytes(file, most = LETTERS), languages).lines.let { if (it.lastOrNull() == "") it.dropLast(1) else it }.forEachIndexed { i, line -> if (exact || line.isNotBlank()) add(line, "${i + 1}") }
            }
            isTable(file.name) -> openTable(file).use { table ->
                for ((sheet, name) in table.sheets.withIndex()) {
                    if (table.sheets.size > 1) add(name)
                    var number = 0
                    table.rows(sheet).collect { row ->
                        number++
                        val text = row.dropLastWhile { it.isBlank() }.joinToString(" │ ")
                        if (text.isNotEmpty()) add(text, if (table.sheets.size > 1) "$name · $number" else "$number")
                    }
                }
            }
            else -> wording(file).let { found -> pending = found.pending; for ((text, spot) in found.lines) add(text, words(spot)) }
        }
        return Found(lines, pending)
    }
}
