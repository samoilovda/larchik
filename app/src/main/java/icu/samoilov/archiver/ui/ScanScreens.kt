package icu.samoilov.archiver.ui

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.*
import icu.samoilov.archiver.*
import icu.samoilov.archiver.R
import icu.samoilov.archiver.scan.*
import kotlinx.coroutines.*
import kotlin.math.roundToInt

@Composable
internal fun hasCamera(): Boolean {
    val context = LocalContext.current
    return produceState(false) {
        value = withContext(Dispatchers.IO) { Intent(MediaStore.ACTION_IMAGE_CAPTURE).resolveActivity(context.packageManager) != null }
    }.value
}

@Composable
internal fun MoreScope.ScanAction(model: ArchiverModel) {
    if (hasCamera()) item(R.string.doc_scan, Icons.Outlined.DocumentScanner) { model.documents.scan(emptyList()) }
}

@Composable
internal fun Camera(model: ArchiverModel) {
    val docs = model.documents
    val contract = remember { object : ActivityResultContracts.TakePicture() {
        override fun createIntent(context: Context, input: Uri) = super.createIntent(context, input).apply {
            clipData = ClipData.newRawUri("", input)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
    } }
    val launcher = rememberLauncherForActivityResult(contract, docs::captured)
    val uri = docs.camera
    LaunchedEffect(uri) {
        if (uri != null) {
            docs.camera = null
            try { launcher.launch(uri) }
            catch (_: ActivityNotFoundException) { docs.captured(false); model.error = model.words(R.string.doc_no_camera) }
            catch (_: SecurityException) { docs.captured(false); model.error = model.words(R.string.doc_no_camera) }
        }
    }
}

@Composable
internal fun ColumnScope.PhotoEditor(model: ArchiverModel, b: Book, at: Int, back: () -> Unit) {
    val initial = b.list.pages[at]
    var page by remember { mutableStateOf(initial) }
    var all by remember { mutableStateOf(false) }
    var flat by remember { mutableStateOf(false) }
    val source by produceState<android.graphics.Bitmap?>(null, initial.file) {
        try {
            val (image, hint) = withContext(Dispatchers.IO) {
                val image = smallPhoto(initial.file, 1200)
                image to if (b.shot) image.sheet { ensureActive() } else initial.frame
            }
            page = initial.copy(frame = hint)
            value = image
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { model.error = model.words(R.string.no_picture); back() }
    }
    fun finish(another: Boolean) {
        b.list = b.list.edit(at, page, all)
        b.editing = null
        b.shot = false
        if (another) model.documents.capture()
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        BackButton(back)
        Text(stringResource(R.string.page, at + 1), Modifier.weight(1f))
        if (source != null) {
            Tool(Icons.Outlined.CropFree, stringResource(R.string.doc_whole)) { flat = false; page = page.copy(frame = whole) }
            Tool(Icons.Outlined.RotateRight, stringResource(R.string.doc_right)) { page = page.rotate(90) }
            Tool(Icons.Outlined.Visibility, stringResource(R.string.doc_preview), checked = flat) { flat = !flat }
        }
    }
    Box(Modifier.weight(1f).fillMaxWidth().background(Color.Black), Alignment.Center) {
        val input = source
        if (input == null) CircularProgressIndicator()
        else {
            val request = if (flat) page else page.copy(frame = whole)
            val image by produceState<ImageBitmap?>(null, request) {
                value = withContext(Dispatchers.Default) { request.preview(input) { ensureActive() }.asImageBitmap() }
            }
            image?.let {
                if (flat) Image(it, stringResource(R.string.doc_preview), Modifier.fillMaxSize())
                else Corners(it, page.frame) { frame -> page = page.copy(frame = frame) }
            }
        }
    }
    Strip {
        for ((look, label) in listOf(null to R.string.doc_original, Looks.White to R.string.doc_white, Looks.BlackWhite to R.string.doc_mono, Looks.Bright to R.string.doc_bright)) {
            FilterChip(page.look == look, { page = page.copy(look = look) }, { Text(stringResource(label)) }, Modifier.padding(horizontal = 3.dp).heightIn(min = 48.dp))
        }
    }
    Strip {
        Button({ finish(false) }, enabled = source != null) { Text(stringResource(R.string.install_done)) }
        if (b.scan && hasCamera()) Action(R.string.doc_more, source != null) { finish(true) }
        Row(Modifier.heightIn(min = 48.dp).clickable { all = !all }.semantics { selected = all }, verticalAlignment = Alignment.CenterVertically) {
            Checkbox(all, null, Modifier.padding(8.dp))
            Text(stringResource(R.string.doc_all))
        }
    }
}

@Composable
private fun Corners(image: ImageBitmap, frame: Quad, change: (Quad) -> Unit) {
    val latest by rememberUpdatedState(frame)
    val update by rememberUpdatedState(change)
    var finger by remember { mutableStateOf<Offset?>(null) }
    val line = MaterialTheme.colorScheme.primaryContainer
    val labels = listOf(R.string.doc_corner, R.string.doc_edge)
    val directions = listOf(R.string.doc_up, R.string.doc_down, R.string.doc_west, R.string.doc_east).map { stringResource(it) }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val margin = 24.dp
        val ratio = minOf((maxWidth - margin * 2) / image.width, (maxHeight - margin * 2) / image.height).coerceAtLeast(.01.dp)
        val width = ratio * image.width
        val height = ratio * image.height
        val left = (maxWidth - width) / 2
        val top = (maxHeight - height) / 2
        Canvas(Modifier.fillMaxSize().pointerInput(image, width, height) {
            val start = Offset(left.toPx(), top.toPx())
            val w = width.toPx()
            val h = height.toPx()
            val r = margin.toPx()
            awaitEachGesture {
                val down = awaitFirstDown()
                val p = down.position - start
                val points = latest.corners.map { Offset(it.x.toFloat() * w, it.y.toFloat() * h) }
                val hit = latest.hit(p.x.toDouble(), p.y.toDouble(), r.toDouble(), w.roundToInt(), h.roundToInt())
                    ?: points.indices.firstOrNull { i ->
                        val a = points[i]
                        val d = points[(i + 1) % 4] - a
                        val t = (((p.x - a.x) * d.x + (p.y - a.y) * d.y) / d.getDistanceSquared()).coerceIn(0f, 1f)
                        (p - a - d * t).getDistance() <= r
                    }?.plus(4) ?: return@awaitEachGesture
                down.consume()
                finger = down.position
                var moving = latest
                try {
                    while (true) {
                        val event = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                        if (!event.pressed) break
                        val d = event.position - event.previousPosition
                        event.consume()
                        moving = moving.drag(hit, d.x.toDouble() / w, d.y.toDouble() / h)
                        update(moving)
                        finger = event.position
                    }
                } finally { finger = null }
            }
        }) {
            val w = width.toPx()
            val h = height.toPx()
            val origin = Offset(left.toPx(), top.toPx())
            val size = IntSize(w.roundToInt().coerceAtLeast(1), h.roundToInt().coerceAtLeast(1))
            drawImage(image, dstOffset = origin.round(), dstSize = size)
            val points = frame.corners.map { origin + Offset(it.x.toFloat() * w, it.y.toFloat() * h) }
            for (i in points.indices) {
                val a = points[i]
                val b = points[(i + 1) % 4]
                drawLine(Color.Black, a, b, 4.dp.toPx())
                drawLine(line, a, b, 2.dp.toPx())
                drawCircle(Color.Black, 12.dp.toPx(), a)
                drawCircle(line, 10.dp.toPx(), a)
                drawCircle(line, 5.dp.toPx(), (a + b) / 2f)
            }
            finger?.let { p ->
                val r = minOf(54.dp.toPx(), this.size.height / 2)
                val center = Offset(if (p.x < this.size.width / 2) this.size.width - r else r, r)
                clipPath(Path().apply { addOval(androidx.compose.ui.geometry.Rect(center, r)) }) {
                    drawCircle(Color.Black, r, center)
                    drawImage(image, dstOffset = (center - (p - origin) * 3f).round(), dstSize = IntSize(size.width * 3, size.height * 3))
                }
                drawCircle(line, r, center, style = Stroke(2.dp.toPx()))
                drawCircle(Color.Red, 3.dp.toPx(), center, style = Stroke(1.dp.toPx()))
            }
        }
        for (i in 0..7) {
            val a = frame.corners[i % 4]
            val b = frame.corners[if (i < 4) i else (i + 1) % 4]
            val label = stringResource(labels[i / 4], i % 4 + 1)
            Box(Modifier.offset(left + width * ((a.x + b.x) / 2).toFloat() - margin, top + height * ((a.y + b.y) / 2).toFloat() - margin)
                .size(48.dp).semantics {
                    contentDescription = label
                    customActions = listOf(0.0 to -.01, 0.0 to .01, -.01 to 0.0, .01 to 0.0).mapIndexed { n, (x, y) ->
                        CustomAccessibilityAction(directions[n]) { change(frame.drag(i, x, y)); true }
                    }
                })
        }
    }
}
