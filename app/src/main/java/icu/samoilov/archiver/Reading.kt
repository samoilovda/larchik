package icu.samoilov.archiver

import icu.samoilov.archiver.read.reads
import java.io.File

internal class Reading(val item: ArchiverModel.Shown, val file: File, override val folder: File?,
    val archive: ArchiverModel.OpenArchive? = null, val uri: String? = null) : ArchiverModel.Viewing

internal fun readable(name: String) = reads(name) || name.endsWith(".doc", true) || name.endsWith(".xls", true)

private val formats = mapOf(
    "application/epub+zip" to "epub",
    "application/x-fictionbook+xml" to "fb2",
    "application/x-zip-compressed-fb2" to "fb2.zip",
    "application/vnd.openxmlformats-officedocument.wordprocessingml.document" to "docx",
    "application/vnd.oasis.opendocument.text" to "odt",
    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" to "xlsx",
    "application/vnd.oasis.opendocument.spreadsheet" to "ods",
    "text/markdown" to "md",
    "text/html" to "html",
    "application/xhtml+xml" to "xhtml",
    "application/msword" to "doc",
    "application/vnd.ms-excel" to "xls",
    "application/fb2+xml" to "fb2",
    "application/x-fb2" to "fb2",
    "text/x-markdown" to "md",
)

internal fun readingName(name: String, mime: String?): String {
    val extension = formats[mime?.lowercase()] ?: return name
    return if (readable(name)) name else "$name.$extension"
}

internal fun readingMime(name: String): String? {
    val extension = when {
        name.endsWith(".fb2.zip", true) -> "fb2.zip"
        else -> when (val ext = name.substringAfterLast('.', "").lowercase()) {
            "htm" -> "html"
            "markdown" -> "md"
            else -> ext
        }
    }
    return formats.entries.firstOrNull { it.value == extension }?.key
}
