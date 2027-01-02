package icu.samoilov.archiver

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.system.Os
import android.webkit.MimeTypeMap
import java.io.File

private val spare = mapOf("application/pdf" to "pdf", "text/plain" to "txt", "text/csv" to "csv", "text/comma-separated-values" to "csv",
    "text/tab-separated-values" to "tsv", "application/json" to "json", "audio/mpeg" to "mp3", "audio/mp4" to "m4a", "audio/ogg" to "ogg",
    "audio/opus" to "opus", "audio/flac" to "flac", "audio/x-wav" to "wav", "video/mp4" to "mp4", "video/quicktime" to "mov",
    "video/x-matroska" to "mkv", "video/webm" to "webm", "image/jpeg" to "jpg", "image/png" to "png", "image/webp" to "webp", "image/svg+xml" to "svg")

/** Another app knows the type even when the name says nothing. An extension the app shows already is left alone. */
internal fun viewName(name: String, mime: String?, known: (String) -> String? = { null }): String {
    if (Preview.shows(name) || Storage.isArchive(name) || name.appName()) return name
    val type = mime?.lowercase()?.substringBefore(';')?.trim() ?: return name
    val ext = spare[type] ?: known(type) ?: if (type.startsWith("text/")) "txt" else return name
    return if (Preview.shows("a.$ext")) "$name.$ext" else name
}

private fun String.appName() = substringAfterLast('.', "").lowercase() in setOf("apk", "apks", "xapk", "apkm")

/** What the system calls the phone's own storage in different places. */
internal fun publicPath(path: String, root: String): String? {
    val user = root.substringAfterLast('/')
    for (start in listOf("/mnt/user/$user/emulated/$user", "/mnt/pass_through/$user/emulated/$user", "/mnt/runtime/full/emulated/$user",
        "/mnt/androidwritable/$user/emulated/$user", "/mnt/installer/$user/emulated/$user", "/data/media/$user", root))
        if (path.startsWith("$start/")) return root + path.removePrefix(start)
    // A memory card.
    val card = Regex("""/(?:mnt/media_rw|mnt/user/\d+|mnt/pass_through/\d+|storage)/([0-9A-F]{4}-[0-9A-F]{4})/(.+)""").matchEntire(path) ?: return null
    return "/storage/${card.groupValues[1]}/${card.groupValues[2]}"
}

/** The file itself when it lies where the app may read it: there is nothing to copy then, and its neighbours are at hand. */
internal fun Storage.original(context: Context, uri: Uri, root: File): File? = try {
    if (!foreign(uri.scheme, uri.authority, context.packageName + ".files")) null
    else context.contentResolver.openFileDescriptor(uri, "r")?.use { own(it, root) }
} catch (_: Exception) { null }

private fun own(descriptor: ParcelFileDescriptor, root: File): File? {
    val path = publicPath(Os.readlink("/proc/self/fd/${descriptor.fd}"), root.path) ?: return null
    val file = File(path)
    val lent = Os.fstat(descriptor.fileDescriptor)
    if (!file.isFile || !file.canRead()) return null
    val here = Os.stat(path)
    return file.takeIf { here.st_size == lent.st_size && here.st_mtime == lent.st_mtime }
}

internal fun extensionOf(mime: String): String? = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)
