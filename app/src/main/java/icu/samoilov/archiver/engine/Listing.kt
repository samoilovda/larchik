package icu.samoilov.archiver.engine

/** Reads the output of `7zz l -slt -ba`: `Key = value` lines, a blank line after each entry. */
object Listing {
    fun parse(output: String): List<Entry> {
        val entries = mutableListOf<Entry>()
        var fields = mutableMapOf<String, String>()
        fun flush() {
            fields["Path"]?.let { path ->
                entries += Entry(
                    path = path,
                    isFolder = fields["Folder"] == "+" || fields["Attributes"]?.startsWith("D") == true,
                    size = fields["Size"]?.toLongOrNull(),
                    modified = fields["Modified"]?.take(16)?.ifBlank { null },
                    encrypted = fields["Encrypted"] == "+",
                    packed = fields["Packed Size"]?.toLongOrNull(),
                    method = fields["Method"]?.ifBlank { null },
                    crc = fields["CRC"]?.ifBlank { null },
                )
            }
            fields = mutableMapOf()
        }
        for (line in output.lineSequence()) {
            if (line.isBlank()) { flush(); continue }
            val at = line.indexOf(" = ")
            if (at > 0) fields.putIfAbsent(line.substring(0, at), line.substring(at + 3))
        }
        flush()
        return entries
    }

    /** A folder may only be there in the paths of its files. Visit each one once. */
    fun find(entries: List<Entry>, fits: (String) -> Boolean): List<Entry> {
        val found = LinkedHashMap<String, Entry>()
        val folders = HashSet<String>()
        for (entry in entries) {
            val path = entry.path.trimEnd('/')
            if (path.isNotEmpty() && fits(path.substringAfterLast('/'))) {
                if (entry.isFolder) found[path] = entry.copy(path = path) else found.putIfAbsent(path, entry)
            }
            var parent = path.substringBeforeLast('/', "")
            while (parent.isNotEmpty() && folders.add(parent)) {
                if (fits(parent.substringAfterLast('/'))) found.putIfAbsent(parent, Entry(parent, true, null, null, false))
                parent = parent.substringBeforeLast('/', "")
            }
        }
        return found.values.toList()
    }

    class Totals(var files: Int = 0, var size: Long = 0)

    /** How much is in each folder that [folder] shows. */
    fun totals(entries: List<Entry>, folder: String): Map<String, Totals> {
        val prefix = if (folder.isEmpty()) "" else "$folder/"
        val result = HashMap<String, Totals>()
        for (entry in entries) {
            val slash = if (entry.isFolder || !entry.path.startsWith(prefix)) -1 else entry.path.indexOf('/', prefix.length)
            if (slash >= 0) result.getOrPut(entry.path.substring(0, slash), ::Totals).let { it.files++; it.size += entry.size ?: 0 }
        }
        return result
    }

    /** No sorting or building the list just to name the destination. */
    internal fun rootFolder(entries: List<Entry>): String? {
        var name: String? = null
        for (entry in entries) {
            val path = entry.path.trimEnd('/')
            if (path.isEmpty()) continue
            val top = path.substringBefore('/')
            if (top == "." || top == ".." || top != name && name != null || !entry.isFolder && path == top) return null
            name = top
        }
        return name
    }

    /** What [folder] ("" for the top) shows, with folders that only exist inside longer paths. */
    fun children(entries: List<Entry>, folder: String): List<Entry> =
        unsorted(entries, folder).sortedWith(compareBy({ !it.isFolder }, { it.path.lowercase() }))

    internal fun unsorted(entries: List<Entry>, folder: String): List<Entry> {
        val prefix = if (folder.isEmpty()) "" else "$folder/"
        val result = LinkedHashMap<String, Entry>()
        for (entry in entries) {
            val path = entry.path.trimEnd('/')
            // 7zz drops these on extraction, so there is no such folder to go to.
            if (path.split('/').any { it == ".." || it == "." }) {
                if (folder.isEmpty()) result[path] = entry.copy(path = path, isFolder = false)
                continue
            }
            if (!path.startsWith(prefix) || path.length == prefix.length) continue
            val slash = path.indexOf('/', prefix.length)
            if (slash < 0) result[path] = entry.copy(path = path)
            else path.substring(0, slash).let { result.putIfAbsent(it, Entry(it, true, null, null, false)) }
        }
        return result.values.toList()
    }
}
