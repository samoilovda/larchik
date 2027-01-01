package icu.samoilov.archiver.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Undo
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.*
import icu.samoilov.archiver.*
import icu.samoilov.archiver.R
import kotlinx.coroutines.*
import java.io.File
import kotlin.math.roundToInt

@Composable
internal fun ColumnScope.Signing(model: ArchiverModel, b: Book) {
    val view = model.viewing as ArchiverModel.Document
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val file = produceState<File?>(null) {
        value = withContext(Dispatchers.IO) { context.filesDir.resolve("signature.png") }
    }.value ?: return
    var saved by remember { mutableStateOf<Bitmap?>(null) }
    var source by remember { mutableStateOf<Bitmap?>(null) }
    var ink by remember { mutableStateOf<Bitmap?>(null) }
    var blue by remember { mutableStateOf(false) }
    var keep by remember { mutableStateOf(false) }
    var mode by remember { mutableIntStateOf(R.string.doc_draw) }
    var text by remember { mutableStateOf("") }
    var typing by remember { mutableStateOf(false) }
    val lines = remember { mutableStateListOf<List<Dot>>() }
    val color = if (blue) Color(0xff1346bc) else Color.Black
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && model.documents.book === b) model.importInk(b, uri) { source = it; mode = R.string.doc_import }
    }
    LaunchedEffect(Unit) {
        saved = withContext(Dispatchers.IO) { if (file.exists()) BitmapFactory.decodeFile(file.path) else null }
    }
    val picture = ink
    if (b.placing && picture != null) {
        Placement(model, b, view, picture)
        return
    }
    Bar(stringResource(R.string.doc_sign), model.documents::back) {
        Tool(Icons.Outlined.Draw, stringResource(R.string.doc_draw), checked = mode == R.string.doc_draw) { mode = R.string.doc_draw }
        Tool(Icons.Outlined.Image, stringResource(R.string.doc_import), checked = mode == R.string.doc_import) { picker.launch(arrayOf("image/*")) }
        Tool(Icons.Outlined.TextFields, stringResource(R.string.doc_type), checked = mode == R.string.doc_type) { typing = true }
        if (saved != null) More {
            item(R.string.doc_saved, Icons.Outlined.History) { source = saved; mode = R.string.doc_saved }
            item(R.string.doc_forget, Icons.Outlined.DeleteOutline) {
                model.keepInk(b, file, null) {
                    if (source === saved) { source = null; mode = R.string.doc_draw }
                    saved = null
                    keep = false
                }
            }
        }
    }
    EditorBody({ area ->
        Box(area.padding(8.dp), Alignment.Center) {
            when (mode) {
                R.string.doc_draw -> DrawInk(lines, color)
                R.string.doc_type -> Text(text, Modifier.background(Color.White).padding(12.dp), color, maxLines = 1,
                    autoSize = androidx.compose.foundation.text.TextAutoSize.StepBased(10.sp, 48.sp))
                else -> source?.let { Image(it.asImageBitmap(), stringResource(mode), Modifier.fillMaxSize().background(Color.White)) }
            }
        }
    }) { side ->
        Strip(side) {
            if (mode == R.string.doc_draw) {
                Tool(Icons.AutoMirrored.Outlined.Undo, stringResource(R.string.doc_undo)) { if (lines.isNotEmpty()) lines.removeAt(lines.lastIndex) }
                Action(R.string.doc_clear) { lines.clear() }
            }
            FilterChip(!blue, { blue = false }, { Text(stringResource(R.string.doc_black)) }, Modifier.heightIn(min = 48.dp))
            Spacer(Modifier.width(6.dp))
            FilterChip(blue, { blue = true }, { Text(stringResource(R.string.doc_blue)) }, Modifier.heightIn(min = 48.dp))
            if (saved == null) Row(Modifier.heightIn(min = 48.dp).clickable { keep = !keep }.semantics { selected = keep }, verticalAlignment = Alignment.CenterVertically) {
                Checkbox(keep, null, Modifier.padding(8.dp))
                Text(stringResource(R.string.doc_remember))
            }
        }
        Text(stringResource(R.string.doc_ink), style = MaterialTheme.typography.bodySmall)
        if (typing) SheetDialog({ typing = false }) {
            var name by remember { mutableStateOf(text) }
            OutlinedTextField(name, { name = it.take(60) }, singleLine = true, label = { Text(stringResource(R.string.doc_type)) })
            Action(R.string.ok, name.isNotBlank()) { text = name; mode = R.string.doc_type; typing = false }
            Action(R.string.cancel) { typing = false }
        }
        val draw = mode == R.string.doc_draw
        val type = mode == R.string.doc_type
        val enabled = if (draw) lines.isNotEmpty() else if (type) text.isNotBlank() else source != null
        SideEffect { b.hasInk = lines.isNotEmpty() || text.isNotBlank() || source != null && source !== saved }
        Button({
            val strokes = if (draw) lines.toList() else emptyList()
            val input = if (type || draw) null else source
            val name = if (type) text.trim() else ""
            val still = model.documents.current()
            scope.launch {
                val image = withContext(Dispatchers.Default) { signature(input, name, strokes, color.toArgb()) { ensureActive() } }
                if (!still()) return@launch
                if (image == null) model.error = model.words(R.string.doc_no_ink)
                else if (keep && saved == null) model.keepInk(b, file, image) { saved = image; ink = image; b.placing = true }
                else { ink = image; b.placing = true }
            }
        }, Modifier.fillMaxWidth(), enabled = enabled) { Text(stringResource(R.string.doc_place)) }
    }
}

@Composable
private fun DrawInk(lines: MutableList<List<Dot>>, color: Color) {
    val label = stringResource(R.string.doc_field)
    val current = remember { mutableStateListOf<Dot>() }
    Canvas(Modifier.aspectRatio(8f / 3).clipToBounds().background(Color.White).border(1.dp, MaterialTheme.colorScheme.outline)
        .semantics { contentDescription = label }.pointerInput(Unit) {
            awaitEachGesture {
                val down = awaitFirstDown()
                var event = down
                try {
                    while (event.pressed) {
                        val p = event.position
                        current.add(Dot(p.x / size.width, p.y / size.height, event.pressure))
                        event.consume()
                        event = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                    }
                    lines.add(current.toList())
                } finally { current.clear() }
            }
        }) {
        drawIntoCanvas { canvas ->
            val native = canvas.nativeCanvas
            native.strokes(lines, color.toArgb(), size.width, size.height)
            native.strokes(listOf(current), color.toArgb(), size.width, size.height)
        }
    }
    if (lines.isEmpty() && current.isEmpty()) Text(label, color = Color.Gray, style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun ColumnScope.Placement(model: ArchiverModel, b: Book, view: ArchiverModel.Document, ink: Bitmap) {
    var index by remember { mutableIntStateOf(view.page) }
    val marks = remember { mutableStateMapOf<Int, Mark>() }
    var saving by remember { mutableStateOf(false) }
    val n = index + 1
    val count = b.list.pages.size
    val mark = marks[n]
    fun add() {
        val page = b.page(index) ?: run {
            model.error = model.words(R.string.doc_changed)
            b.placing = false
            return
        }
        marks[n] = Mark.place(page.width / page.height, ink.width.toDouble() / ink.height)
    }
    LaunchedEffect(Unit) { add() }
    Bar(stringResource(R.string.one_of, n, count), model.documents::back) {
        if (index > 0) Tool(Icons.Outlined.ChevronLeft, stringResource(R.string.doc_previous_page)) { index-- }
        if (n < count) Tool(Icons.Outlined.ChevronRight, stringResource(R.string.doc_next_page)) { index++ }
        if (mark == null) Tool(Icons.Outlined.Add, stringResource(R.string.doc_place)) { add() }
        else Tool(Icons.Outlined.DeleteOutline, stringResource(R.string.doc_delete_ink)) { marks.remove(n) }
    }
    EditorBody({ area ->
        BoxWithConstraints(area.background(Color.DarkGray), Alignment.Center) {
            val w = constraints.maxWidth
            val h = constraints.maxHeight
            val page by key(index, w, h) { produceState<ImageBitmap?>(null) { value = view.pages.page(index, w, h, 1f) } }
            page?.let { image ->
                val ratio = minOf(maxWidth / image.width, maxHeight / image.height)
                val width = image.width * ratio
                val height = image.height * ratio
                Box(Modifier.size(width, height)) {
                    Image(image, stringResource(R.string.page, n), Modifier.fillMaxSize())
                    if (mark != null) key(n) { Stamp(ink.asImageBitmap(), mark) { marks[n] = it } }
                }
            }
        }
    }) { _ ->
        if (mark != null) Text(stringResource(R.string.doc_resize), style = MaterialTheme.typography.bodySmall)
        Button({ saving = true }, Modifier.fillMaxWidth(), enabled = marks.isNotEmpty()) { Text(stringResource(R.string.doc_save)) }
    }
    if (saving) SaveBook(b, b.list.pages, { saving = false }) { model.documents.write(it, b.list.pages, marks.toMap(), ink) }
}

@Composable
private fun Stamp(ink: ImageBitmap, mark: Mark, update: (Mark) -> Unit) {
    val latest by rememberUpdatedState(mark)
    val label = stringResource(R.string.doc_place)
    val actions = listOf(R.string.doc_west, R.string.doc_east, R.string.doc_up, R.string.doc_down, R.string.doc_smaller, R.string.doc_bigger).map { stringResource(it) }
    Canvas(Modifier.fillMaxSize().semantics {
        contentDescription = label
        customActions = actions.mapIndexed { i, title ->
            CustomAccessibilityAction(title) {
                update(when (i) {
                    0 -> mark.move(-.02, 0.0)
                    1 -> mark.move(.02, 0.0)
                    2 -> mark.move(0.0, -.02)
                    3 -> mark.move(0.0, .02)
                    4 -> mark.resize(.9)
                    else -> mark.resize(1.1)
                })
                true
            }
        }
    }.pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown()
            val m = latest
            val start = Offset((m.x * size.width).toFloat(), (m.y * size.height).toFloat())
            val extent = Offset((m.width * size.width).toFloat(), (m.height * size.height).toFloat())
            val resize = (down.position - start - extent).getDistance() <= 24.dp.toPx()
            down.consume()
            while (true) {
                val event = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                if (!event.pressed) break
                val d = event.position - down.position
                event.consume()
                update(if (resize) m.resize(1.0 + (d.x * extent.x + d.y * extent.y) / extent.getDistanceSquared())
                    else m.move(d.x.toDouble() / size.width, d.y.toDouble() / size.height))
            }
        }
    }) {
        val start = Offset((mark.x * size.width).toFloat(), (mark.y * size.height).toFloat())
        val extent = Offset((mark.width * size.width).toFloat(), (mark.height * size.height).toFloat())
        drawImage(ink, dstOffset = start.round(), dstSize = IntSize(extent.x.roundToInt().coerceAtLeast(1), extent.y.roundToInt().coerceAtLeast(1)))
        drawRect(Color.Blue, start, androidx.compose.ui.geometry.Size(extent.x, extent.y), style = Stroke(1.dp.toPx()))
        drawCircle(Color.Blue, 9.dp.toPx(), start + extent)
    }
}
