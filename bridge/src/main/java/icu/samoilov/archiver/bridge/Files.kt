package icu.samoilov.archiver.bridge

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.core.content.IntentCompat
import icu.samoilov.archiver.bridge.net.Outgoing
import icu.samoilov.archiver.bridge.net.Sink
import icu.samoilov.archiver.bridge.net.Store
import java.io.IOException
import java.io.InputStream

/** Received files go to Download/Larchik through the media store, which lets an app add files there without any permission. */
internal class Downloads(context: Context) : Store {
    private val resolver: ContentResolver = context.contentResolver
    private val folder = Environment.DIRECTORY_DOWNLOADS + "/Larchik"
    private val table = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

    /** With a little left over: a phone filled to the last byte stops working. */
    override fun free(): Long = StatFs(Environment.getExternalStorageDirectory().path).availableBytes - 64L * 1024 * 1024

    override fun create(name: String): Sink {
        // The type comes from the name, never from the sender: with another one Android would add an extension of its own.
        val ext = name.substringAfterLast('.', "").lowercase()
        val type = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
        val uri = insert(name, type) ?: insert(numbered(name), type) ?: throw IOException("cannot create")
        val stream = try { resolver.openOutputStream(uri) ?: throw IOException("cannot write") } catch (e: Exception) { resolver.delete(uri, null, null); throw e }
        return object : Sink {
            override val output = stream
            // Here the media store gives the file its real name, with a number if that one is taken.
            override fun commit() { if (resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) != 1) throw IOException("cannot finish") }
            override fun discard() { resolver.delete(uri, null, null) }
        }
    }

    private fun insert(name: String, type: String): Uri? = try {
        resolver.insert(table, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name); put(MediaStore.MediaColumns.MIME_TYPE, type)
            put(MediaStore.MediaColumns.RELATIVE_PATH, folder); put(MediaStore.MediaColumns.IS_PENDING, 1)
        })
    } catch (_: IllegalStateException) { null }

    /** The media store gives up after some thirty equal names. */
    private fun numbered(name: String): String {
        val ext = name.substringAfterLast('.', "").let { if (it.isEmpty() || it.length + 1 == name.length) "" else ".$it" }
        return "${name.removeSuffix(ext)} (${System.currentTimeMillis()})$ext"
    }

    /** Halves of files from a time when the app was killed in the middle. */
    fun tidy() {
        val query = Bundle().apply {
            putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_ONLY)
            putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "${MediaStore.MediaColumns.RELATIVE_PATH}=?")
            putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf("$folder/"))
        }
        try {
            // Without permissions only our own files are in the answer.
            resolver.query(table, arrayOf(MediaStore.MediaColumns._ID), query, null)?.use { while (it.moveToNext()) resolver.delete(Uri.withAppendedPath(table, it.getString(0)), null, null) }
        } catch (_: Exception) {}
    }
}

internal class SharedFile(private val resolver: ContentResolver, private val uri: Uri, override val name: String, override val size: Long, override val type: String) : Outgoing {
    override fun open(): InputStream = resolver.openInputStream(uri) ?: throw IOException("cannot read")

    companion object {
        const val MOST = 1000

        /**
         * What another app handed over. It is trusted with nothing: a path or an address inside this app would make us read,
         * with our own rights, what the caller cannot, so only content of other apps passes.
         */
        fun uris(context: Context, intent: Intent): List<Uri> {
            val extra = try { IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java) ?: listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)) } catch (_: RuntimeException) { emptyList() }
            // Some messengers send only ClipData.
            val all = extra.filterNotNull().ifEmpty { intent.clipData?.let { clip -> (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri } }.orEmpty() }
            return all.distinct().filter { it.scheme == ContentResolver.SCHEME_CONTENT && foreign(context, it.authority) }
        }

        private fun foreign(context: Context, authority: String?): Boolean {
            // "10@name" means the same provider for another user of the phone.
            val name = authority?.substringAfterLast('@')?.ifEmpty { null } ?: return false
            return !name.startsWith(context.packageName, ignoreCase = true) && context.packageManager.resolveContentProvider(name, 0)?.packageName != context.packageName
        }

        /** Null for what cannot be read. The length has to be exact, so without one the file is read through to count. */
        fun read(context: Context, uri: Uri): SharedFile? = try {
            val resolver = context.contentResolver
            val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst() && !it.isNull(0)) it.getString(0) else null }
                ?.substringAfterLast('/')?.take(255)?.ifBlank { null } ?: uri.lastPathSegment?.substringAfterLast('/')?.take(255)?.ifBlank { null } ?: "file"
            val size = resolver.openAssetFileDescriptor(uri, "r")?.use { it.length }?.takeIf { it >= 0 } ?: resolver.openInputStream(uri)!!.use { input ->
                val buffer = ByteArray(64 * 1024)
                var sum = 0L
                while (true) { val n = input.read(buffer); if (n < 0) break; sum += n }
                sum
            }
            SharedFile(resolver, uri, name, size, resolver.getType(uri)?.takeIf { it.length < 100 } ?: "application/octet-stream")
        } catch (_: Exception) { null }
    }
}
