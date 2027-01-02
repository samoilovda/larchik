package icu.samoilov.archiver.engine

/** What the search inside files tells, a line at a time. See core/src/grep.rs. */
object Grep {
    sealed interface Line
    /** @property place l12, p12, s3, n3, h2, f2, m2, cSheet1!B4, and g5 for a page of a PDF */
    class Hit(val path: String, val entry: String, val inner: String, val place: String, val start: Int, val length: Int, val text: String) : Line
    class More(val path: String, val entry: String, val inner: String, val count: Long) : Line
    class Problem(val path: String, val entry: String, val inner: String, val reason: String, val detail: String) : Line
    class Progress(val percent: Int) : Line
    class Done(val files: Long, val limited: Boolean) : Line

    /** @param name turns a name whose encoding is not known into letters */
    fun line(fields: List<String>, name: (String) -> String): Line? {
        fun name(at: Int) = if (fields[at] == "r") name(fields[at + 1]) else fields[at + 1]
        return when (fields[0]) {
            "H" -> {
                val text = fields[9]
                // A snippet is not to take the screen down with it, whatever it says of itself.
                val start = fields[7].toInt().coerceIn(0, text.length)
                Hit(fields[1], name(2), name(4), fields[6], start, fields[8].toInt().coerceIn(0, text.length - start), text)
            }
            "M" -> More(fields[1], name(2), name(4), fields[6].toLong())
            "F" -> Problem(fields[1], name(2), name(4), fields[6], fields[7])
            "P" -> Progress(fields[1].toInt())
            "D" -> Done(fields[3].toLong(), fields[6] == "1")
            else -> null
        }
    }
}

/** The short of a log. See core/src/logs.rs. */
class LogSummary(val now: Side, val old: Side, val groups: List<Group>) {
    class Side(val lines: Long, val first: String, val last: String, val levels: Map<String, Long>, val full: Boolean)
    /** @property mark - without an older log, else new, gone, more, fewer or same */
    class Group(val mark: String, val level: String, val count: Long, val before: Long?, val first: Long, val last: Long, val message: String, val example: String)

    class Reader {
        private class Draft { var lines = 0L; var first = ""; var last = ""; val levels = linkedMapOf<String, Long>(); var full = false }
        private val sides = mapOf("n" to Draft(), "o" to Draft())
        private val groups = mutableListOf<Group>()
        fun add(fields: List<String>) {
            val side = sides[fields.getOrNull(1)]
            when (fields[0]) {
                "N" -> side?.lines = fields[2].toLong()
                "T" -> side?.let { it.first = fields[2]; it.last = fields[3] }
                "C" -> side?.levels?.put(fields[2], fields[3].toLong())
                "O" -> side?.full = true
                "G" -> groups += Group(fields[1], fields[2], fields[3].toLong(), fields[4].toLongOrNull(), fields[5].toLong(), fields[6].toLong(), fields[7], fields[8])
            }
        }
        private fun Draft.done() = Side(lines, first, last, levels, full)
        fun done() = LogSummary(sides.getValue("n").done(), sides.getValue("o").done(), groups)
    }
}
