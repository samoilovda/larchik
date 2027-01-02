package icu.samoilov.archiver

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

class Table(private val text: CharSequence, val separator: Char = guess(text)) {
    val head: Boolean by lazy {
        val sample = parse(text.take(32768), separator).take(12).toList()
        val first = sample.firstOrNull().orEmpty()
        val body = sample.drop(1)
        first.isNotEmpty() && body.isNotEmpty() && first.all { cell -> cell.any(Char::isLetter) } &&
            first.distinct().size == first.size && first.indices.any { i ->
                body.count { it.getOrNull(i)?.trim()?.toDoubleOrNull() != null } > body.size / 2
            }
    }

    fun rows(check: () -> Unit = {}): Sequence<List<String>> = parse(text, separator, check)

    companion object {
        private fun parse(text: CharSequence, separator: Char, check: () -> Unit = {}) = sequence<List<String>> {
            var i = if (text.startsWith('\uFEFF')) 1 else 0
            val cell = StringBuilder()
            while (i < text.length) {
                check()
                val row = mutableListOf<String>()
                var quoted = false
                while (true) {
                    if (i and 4095 < 2) check()
                    val c = text.getOrNull(i++)
                    when {
                        c == null -> { row += cell.toString(); cell.clear(); break }
                        quoted && c == '"' && text.getOrNull(i) == '"' -> { cell.append('"'); i++ }
                        quoted && c == '"' -> quoted = false
                        quoted -> cell.append(c)
                        c == '"' && cell.isEmpty() -> quoted = true
                        c == separator -> { row += cell.toString(); cell.clear() }
                        c == '\r' || c == '\n' -> {
                            if (c == '\r' && text.getOrNull(i) == '\n') i++
                            row += cell.toString()
                            cell.clear()
                            break
                        }
                        else -> cell.append(c)
                    }
                }
                yield(row)
            }
        }

        private fun guess(text: CharSequence): Char {
            val marks = ",;\t|"
            val counts = Array(marks.length) { IntArray(16) }
            var quoted = false
            var row = 0
            var i = 0
            while (i < minOf(text.length, 32768) && row < 16) {
                val c = text[i++]
                when {
                    c == '"' && quoted && text.getOrNull(i) == '"' -> i++
                    c == '"' -> quoted = !quoted
                    quoted -> continue
                    c == '\n' -> row++
                    c == '\r' -> { if (text.getOrNull(i) == '\n') i++; row++ }
                    c in marks -> counts[marks.indexOf(c)][row]++
                }
            }
            return marks[marks.indices.maxBy { i ->
                val widths = counts[i].filter { it > 0 }
                val common = widths.groupingBy { it }.eachCount().values.maxOrNull() ?: 0
                common * 1000 + widths.size * 32 + (widths.minOrNull() ?: 0).coerceAtMost(31)
            }]
        }

        /** UTF-16 offsets, including overlapping matches. */
        suspend fun find(text: CharSequence, query: String): List<IntRange> = withContext(Dispatchers.Default) {
            if (query.isEmpty() || query.length > text.length) return@withContext emptyList()
            fun fold(c: Int) = Character.toLowerCase(Character.toUpperCase(c))
            val pattern = IntArray(query.length)
            val back = IntArray(query.length)
            var length = 0
            var i = 0
            while (i < query.length) {
                if (length and 4095 == 0) currentCoroutineContext().ensureActive()
                val c = query.codePointAt(i)
                pattern[length] = fold(c)
                if (length > 0) {
                    var k = back[length - 1]
                    while (k > 0 && pattern[k] != pattern[length]) k = back[k - 1]
                    back[length] = if (pattern[k] == pattern[length]) k + 1 else k
                }
                length++
                i += Character.charCount(c)
            }
            val result = mutableListOf<IntRange>()
            var matched = 0
            i = 0
            while (i < text.length && result.size < 10_000) {
                if (i and 4095 < 2) currentCoroutineContext().ensureActive()
                val code = Character.codePointAt(text, i)
                val c = fold(code)
                while (matched > 0 && pattern[matched] != c) matched = back[matched - 1]
                if (pattern[matched] == c) matched++
                i += Character.charCount(code)
                if (matched == length) {
                    result += (i - query.length until i)
                    matched = back[matched - 1]
                }
            }
            result
        }
    }
}
