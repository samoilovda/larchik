package icu.samoilov.archiver.bridge.net

import java.text.Normalizer

/** Android puts ".pending-1234567890-" before the name and " (12)" after it, and a name may take 255 bytes at most. */
private const val NAME_BYTES = 200

/** Turns text round, hides itself or breaks the line: with these "gpj.exe" is shown as "exe.jpg". The two joiners stay, emoji and Persian need them. */
private fun hidden(code: Int) = when (Character.getType(code).toByte()) {
    Character.CONTROL, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR, Character.UNASSIGNED, Character.PRIVATE_USE, Character.SURROGATE -> true
    Character.FORMAT -> code != 0x200C && code != 0x200D
    else -> false
}

private fun clean(raw: String) = buildString {
    // A hostile text may be megabytes long, and nobody reads past the first lines.
    Normalizer.normalize(raw.take(4096), Normalizer.Form.NFC).codePoints().forEach { if (!hidden(it)) appendCodePoint(it) }
}

/** A stranger's words for the screen: one line, no tricks with direction. */
internal fun safeText(raw: String, most: Int = 60): String = clean(raw).trim().let { text ->
    if (text.codePointCount(0, text.length) <= most) text else text.substring(0, text.offsetByCodePoints(0, most)).trim() + "…"
}

/** A stranger's file name made into one that stays in its folder. What the request shows is exactly what gets saved. */
internal fun safeName(raw: String): String {
    val last = raw.takeLast(4096).trimEnd('/', '\\').substringAfterLast('/').substringAfterLast('\\')
    val name = clean(last).map { if (it in "<>:\"|?*/\\") '_' else it }.joinToString("").trim().trimStart('.', ' ').trimEnd('.', ' ')
    if (name.isEmpty()) return "file"
    val ext = name.substringAfterLast('.', "").takeIf { it.isNotEmpty() && it.toByteArray().size <= 20 && it.length + 1 < name.length }?.let { ".$it" }.orEmpty()
    return cut(name.removeSuffix(ext), NAME_BYTES - ext.toByteArray().size).trimEnd() + ext
}

private fun cut(text: String, bytes: Int): String {
    var size = 0
    var at = 0
    while (at < text.length) {
        val code = text.codePointAt(at)
        size += when { code < 0x80 -> 1; code < 0x800 -> 2; code < 0x10000 -> 3; else -> 4 }
        if (size > bytes) return text.substring(0, at)
        at += Character.charCount(code)
    }
    return text
}

/** Equal names in one parcel get numbers, also those that differ only in case: shared storage takes them for one. */
internal fun distinct(names: List<String>): List<String> {
    val taken = HashSet<String>()
    val next = HashMap<String, Int>()
    return names.map { name ->
        if (taken.add(name.lowercase())) return@map name
        val ext = name.substringAfterLast('.', "").takeIf { it.isNotEmpty() && it.length + 1 < name.length }?.let { ".$it" }.orEmpty()
        var n = next[name.lowercase()] ?: 1
        while (!taken.add("${name.removeSuffix(ext)} ($n)$ext".lowercase())) n++
        next[name.lowercase()] = n + 1
        "${name.removeSuffix(ext)} ($n)$ext"
    }
}
