package icu.samoilov.archiver.ui

import android.content.ContentUris
import android.content.Context
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Album
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.IOException

/** Small covers from what the phone keeps for its music. Those seen last stay in memory. */
private object Covers {
    private const val SIDE = 128
    private val kept = object : LruCache<Long, ImageBitmap>(16 shl 20) {
        override fun sizeOf(key: Long, value: ImageBitmap) = value.width * value.height * 4
    }
    private val none = HashSet<Long>()
    private val few = Dispatchers.IO.limitedParallelism(2)

    fun ready(id: Long): ImageBitmap? = kept[id]
    fun missing(id: Long) = id == 0L || id in none

    suspend fun load(context: Context, id: Long): ImageBitmap? {
        var failed = false
        val found = withContext(few) {
            try { context.contentResolver.loadThumbnail(ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id), Size(SIDE, SIDE), null).asImageBitmap() }
            catch (_: IOException) { null } catch (_: RuntimeException) { failed = true; null }
        }
        if (found != null) kept.put(id, found) else if (!failed) none += id
        return found
    }
}

@Composable
internal fun SmallCover(id: Long, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val cover by key(id) { produceState(Covers.ready(id)) {
        if (value != null || Covers.missing(id)) return@produceState
        // Rows that only fly by are not worth reading a file for.
        delay(120)
        value = Covers.load(context, id)
    } }
    val colors = MaterialTheme.colorScheme
    Box(modifier.size(44.dp).clip(MaterialTheme.shapes.small).background(colors.surfaceVariant), Alignment.Center) {
        cover?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) } ?: Icon(Icons.Outlined.Album, null, tint = colors.onSurfaceVariant)
    }
}
