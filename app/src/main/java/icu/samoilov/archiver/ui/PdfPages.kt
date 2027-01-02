package icu.samoilov.archiver.ui

import android.graphics.pdf.PdfRenderer
import android.util.LruCache
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Undo
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.toOffset
import androidx.compose.ui.unit.toSize
import androidx.compose.ui.window.Dialog
import icu.samoilov.archiver.*
import icu.samoilov.archiver.R
import icu.samoilov.archiver.scan.preview
import icu.samoilov.archiver.scan.smallPhoto
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

@Composable
internal fun MoreScope.DocumentActions(model: ArchiverModel) {
    val paths = model.selected
    if (paths.isEmpty()) return
    val info = model.active.search?.info ?: model.page.info
    val photos = Preview.isPicture(paths.first())
    if (!photos && (paths.size < 2 || !Preview.isPdf(paths.first()))) return
    val files by key(paths, info) { produceState<List<File>?>(null) {
        value = withContext(Dispatchers.Default) {
            paths.map { path ->
                ensureActive()
                val file = File(path)
                if (info[file]?.folder == true || !(if (photos) Preview.isPicture(path) else Preview.isPdf(path))) return@withContext null
                file
            }
        }
    } }
    val sources = files ?: return
    if (photos) {
        val allowed by key(sources) { produceState(false) {
            value = withContext(Dispatchers.Default) { sources.all { ensureActive(); canLighten(it) } }
        } }
        if (allowed) item(R.string.lighter, Icons.Outlined.PhotoSizeSelectSmall) { model.lighter = sources }
        if (sources.size in 2..STITCHED) item(R.string.stitch, Icons.Outlined.VerticalAlignCenter) { model.stitch(sources.sortedWith(compareBy(Storage.natural) { it.path })) }
        item(R.string.doc_make, Icons.Outlined.PictureAsPdf) { model.documents.scan(sources) }
    } else item(R.string.doc_join, Icons.Outlined.LibraryBooks) { model.documents.open(sources) }
}

@Composable
internal fun DocumentEditor(model: ArchiverModel, b: Book) {
    val docs = model.documents
    val at = b.editing
    if (b.dropping) AlertDialog(
        onDismissRequest = { b.dropping = false },
        title = { Text(stringResource(R.string.drop_question)) },
        confirmButton = { TextButton({ docs.drop(b) }) { Text(stringResource(R.string.drop_changes)) } },
        dismissButton = { TextButton({ b.dropping = false }) { Text(stringResource(R.string.cancel)) } },
    )
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)).imePadding()) {
            when {
                b.sign -> Signing(model, b)
                at != null -> key(at, b.shot) { PhotoEditor(model, b, at, docs::back) }
                else -> PageGrid(model, b)
            }
        }
    }
}

@Composable
internal fun Draft(model: ArchiverModel) {
    val docs = model.documents
    val b = docs.draft ?: return
    if (model.busy != null || docs.book != null) return
    val count = b.list.pages.size
    AlertDialog(
        onDismissRequest = { docs.draft = null },
        title = { Text(pluralStringResource(R.plurals.doc_draft, count, count)) },
        confirmButton = { TextButton({ docs.resume(b) }) { Text(stringResource(R.string.doc_continue)) } },
        dismissButton = { TextButton({ docs.drop(b) }) { Text(stringResource(R.string.doc_delete)) } },
    )
}

@Composable
internal fun ColumnScope.EditorBody(content: @Composable (Modifier) -> Unit, controls: @Composable (Boolean) -> Unit) {
    val window = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.toSize().toDpSize() }
    if (window.height < 480.dp) {
        Row(Modifier.weight(1f).fillMaxWidth().navigationBarsPadding()) {
            content(Modifier.weight(1f).fillMaxHeight())
            Surface(Modifier.width(minOf(260.dp, window.width / 2)).fillMaxHeight(), color = MaterialTheme.colorScheme.surfaceContainer) {
                Column(Modifier.verticalScroll(rememberScrollState()).padding(12.dp, 8.dp)) { controls(true) }
            }
        }
    } else {
        content(Modifier.weight(1f).fillMaxWidth())
        Bottom { controls(false) }
    }
}

@Composable
internal fun Strip(wrap: Boolean = false, content: @Composable RowScope.() -> Unit) {
    val tall = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.height.toDp() >= 560.dp }
    if (wrap || tall && !largeText()) FlowRow(Modifier.fillMaxWidth().padding(horizontal = 4.dp), itemVerticalAlignment = Alignment.CenterVertically, content = content)
    else Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically, content = content)
}

@Composable
internal fun Action(label: Int, enabled: Boolean = true, act: () -> Unit) {
    TextButton(act, Modifier.heightIn(min = 48.dp), enabled) { Text(stringResource(label)) }
}

@Composable
internal fun SheetDialog(close: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Dialog(close) {
        Surface(shape = MaterialTheme.shapes.extraLarge) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp), Arrangement.spacedBy(8.dp), content = content)
        }
    }
}

@Composable
internal fun SaveBook(b: Book, pages: List<DocPage>, close: () -> Unit, save: (String) -> Unit) {
    val initial = when {
        b.sign -> stringResource(R.string.doc_signed_name, b.name)
        !b.scan -> stringResource(R.string.doc_pages_name, b.name)
        pages.size == 1 && pages.first().file.parentFile != b.dir -> pages.first().file.nameWithoutExtension + ".pdf"
        else -> stringResource(R.string.doc_scan_name, LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH-mm")))
    }
    var name by remember { mutableStateOf(initial) }
    val info = remember(pages) { pages.map { it.file }.distinct().mapNotNull { b.info[it] } }
    val risks = listOfNotNull(
        if (info.any { it.form }) stringResource(R.string.doc_forms) else null,
        if (info.any { it.outline }) stringResource(R.string.doc_outline) else null,
        if (info.any { it.attachments }) stringResource(R.string.doc_attachments) else null,
    )
    SheetDialog(close) {
        Text(stringResource(R.string.doc_save), style = MaterialTheme.typography.titleLarge)
        OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text(stringResource(R.string.doc_name)) })
        Text(place(b.home), style = MaterialTheme.typography.bodySmall)
        if (pages.any { it.number == 0 && it.look != icu.samoilov.archiver.scan.Looks.BlackWhite }) {
            for ((q, label) in listOf(60 to R.string.doc_small, 80 to R.string.doc_normal, 92 to R.string.doc_best)) {
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable { b.quality = q }.semantics { selected = b.quality == q }, verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(b.quality == q, null, Modifier.padding(8.dp))
                    Text(stringResource(label))
                }
            }
        }
        if (info.any { it.signed }) Text(stringResource(R.string.doc_signatures), color = MaterialTheme.colorScheme.error)
        if (risks.isNotEmpty()) Text(stringResource(R.string.doc_loss, risks.joinToString(", ")), color = MaterialTheme.colorScheme.error)
        val base = name.trim().let { if (it.endsWith(".pdf", true)) it.dropLast(4) else it }
        Button({ close(); save(base + ".pdf") }, Modifier.fillMaxWidth(), enabled = Storage.goodName(base) && Storage.safe(base) == base) { Text(stringResource(R.string.save)) }
        TextButton(close, Modifier.fillMaxWidth()) { Text(stringResource(R.string.cancel)) }
    }
}

private class Thumbnails {
    private val lock = Mutex()
    private var source: File? = null
    private var pdf: PdfRenderer? = null
    private val cache = LruCache<DocPage, ImageBitmap>(32)

    suspend fun close() = withContext(NonCancellable + Dispatchers.IO) { lock.withLock { pdf?.close(); pdf = null } }

    suspend fun get(page: DocPage): ImageBitmap? = withContext(Dispatchers.IO) {
        lock.withLock {
            ensureActive()
            cache.get(page)?.let { return@withLock it }
            try {
                val bitmap = if (page.number == 0) {
                    val source = smallPhoto(page.file, 240)
                    try { page.preview(source) { ensureActive() } } finally { source.recycle() }
                } else {
                    if (source != page.file) {
                        pdf?.close()
                        pdf = null
                        source = null
                        pdf = page.file.renderer()
                        source = page.file
                    }
                    pdf!!.openPage(page.number - 1).use { it.render(paper(it.width, it.height, whole, 240).pixels) }
                }
                bitmap.asImageBitmap().also { cache.put(page, it) }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { null }
        }
    }
}

@Composable
private fun ColumnScope.PageGrid(model: ArchiverModel, b: Book) {
    val docs = model.documents
    val list = b.list
    val pages = list.pages
    val count = pages.size
    var selected by remember(list) { mutableStateOf(setOf<Int>()) }
    var anchor by remember(list) { mutableIntStateOf(0) }
    var saving by remember { mutableStateOf<List<DocPage>?>(null) }
    var position by remember { mutableStateOf(false) }
    var insert by remember { mutableIntStateOf(0) }
    var pdf by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
        if (it.isNotEmpty() && docs.book === b) docs.add(it, pdf, insert)
    }
    fun add(document: Boolean, after: Boolean) {
        pdf = document
        insert = if (after) selected.max() + 1 else count
        picker.launch(arrayOf(if (document) "application/pdf" else "image/*"))
    }
    val camera = b.scan && hasCamera()
    val title = if (selected.isEmpty()) stringResource(R.string.doc_pages) else stringResource(R.string.picked, selected.size)
    Bar(title, docs::back) {
        if (list.canUndo) Tool(Icons.AutoMirrored.Outlined.Undo, stringResource(R.string.doc_undo)) { docs.change(list.undo()) }
        if (!b.scan) Tool(Icons.Outlined.SelectAll, stringResource(if (selected.size == count) R.string.drop_picked else R.string.pick_all)) {
            selected = if (selected.size == count) emptySet() else pages.indices.toSet()
        }
        More {
            item(R.string.doc_photos, Icons.Outlined.AddPhotoAlternate) { add(false, false) }
            if (!b.scan) item(R.string.doc_add_pdf, Icons.Outlined.PostAdd) { add(true, false) }
            if (selected.isNotEmpty()) {
                item(R.string.doc_after_photos, Icons.Outlined.AddPhotoAlternate) { add(false, true) }
                item(R.string.doc_after_pdf, Icons.Outlined.PostAdd) { add(true, true) }
                item(R.string.doc_extract, Icons.Outlined.FileCopy) { saving = pages.filterIndexed { i, _ -> i in selected } }
            }
        }
    }
    if (selected.isNotEmpty()) Strip {
        Tool(Icons.Outlined.RotateLeft, stringResource(R.string.doc_left)) { docs.change(list.rotate(selected, -90)) }
        Tool(Icons.Outlined.RotateRight, stringResource(R.string.doc_right)) { docs.change(list.rotate(selected, 90)) }
        Tool(Icons.Outlined.DeleteOutline, stringResource(R.string.doc_remove)) { docs.change(list.remove(selected)) }
        Action(R.string.doc_move) { position = true }
    }
    val thumbnails = remember { Thumbnails() }
    LaunchedEffect(Unit) { try { awaitCancellation() } finally { thumbnails.close() } }
    val grid = rememberLazyGridState()
    var drag by remember { mutableStateOf<Offset?>(null) }
    val dest by remember { derivedStateOf {
        drag?.let { point -> grid.layoutInfo.visibleItemsInfo.firstOrNull {
            val d = point - it.offset.toOffset()
            d.x >= 0 && d.y >= 0 && d.x < it.size.width && d.y < it.size.height
        }?.index }
    } }
    LaunchedEffect(drag != null) {
        while (isActive) {
            val y = drag?.y ?: break
            val h = grid.layoutInfo.viewportSize.height
            if (y < 60) grid.scrollBy(-18f) else if (y > h - 60) grid.scrollBy(18f)
            delay(16)
        }
    }
    // Keep the gesture on the grid when the original handle scrolls out of view.
    val reorder = Modifier.pointerInput(list, selected) {
        awaitEachGesture {
            val down = awaitFirstDown()
            val pad = grid.layoutInfo.beforeContentPadding
            val point = down.position - Offset(0f, pad.toFloat())
            val item = grid.layoutInfo.visibleItemsInfo.firstOrNull {
                val d = point - it.offset.toOffset()
                d.x in 0f..52.dp.toPx() && d.y in (it.size.height - 52.dp.toPx())..it.size.height.toFloat()
            } ?: return@awaitEachGesture
            down.consume()
            try {
                while (true) {
                    val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                    change.consume()
                    if (!change.pressed) {
                        val i = item.index
                        dest?.takeIf { it != i }?.let { docs.change(list.move(if (i in selected) selected else setOf(i), it)) }
                        break
                    }
                    drag = change.position - Offset(0f, pad.toFloat())
                }
            } finally { drag = null }
        }
    }
    EditorBody({ area ->
        LazyVerticalGrid(GridCells.Adaptive(148.dp), area.then(reorder), grid, contentPadding = PaddingValues(6.dp)) {
            itemsIndexed(pages) { i, page ->
                val label = stringResource(R.string.page, i + 1)
                val chosen = i in selected
                val bg = when {
                    i == dest -> MaterialTheme.colorScheme.tertiaryContainer
                    chosen -> MaterialTheme.colorScheme.primaryContainer
                    else -> MaterialTheme.colorScheme.surfaceContainer
                }
                Column(Modifier.padding(4.dp).background(bg, MaterialTheme.shapes.medium)) {
                    val thumb by key(page) { produceState<ImageBitmap?>(null) { value = thumbnails.get(page) } }
                    Box(Modifier.fillMaxWidth().height(138.dp).combinedClickable(
                        onLongClickLabel = stringResource(R.string.doc_range),
                        onLongClick = if (b.scan) null else ({
                            selected = selected + (minOf(anchor, i)..maxOf(anchor, i))
                        }),
                        onClick = {
                            if (b.scan) b.editing = i
                            else { anchor = i; selected = if (chosen) selected - i else selected + i }
                        }
                    ).semantics { this.selected = chosen }.padding(8.dp), Alignment.Center) {
                        thumb?.let {
                            Image(it, label, Modifier.fillMaxSize().graphicsLayer { if (page.number > 0) rotationZ = page.turn.toFloat() })
                        } ?: Text(label)
                        if (chosen) Icon(Icons.Outlined.CheckCircle, null, Modifier.align(Alignment.TopEnd), tint = MaterialTheme.colorScheme.primary)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Outlined.DragIndicator, stringResource(R.string.doc_drag), Modifier.size(48.dp).padding(12.dp))
                        Text((i + 1).toString(), Modifier.weight(1f), maxLines = 1,
                            style = MaterialTheme.typography.bodyLarge, autoSize = TextAutoSize.StepBased(10.sp, 16.sp))
                        More {
                            if (i > 0) item(R.string.doc_earlier, Icons.Outlined.ArrowUpward) { docs.change(list.move(setOf(i), i - 1)) }
                            if (i < pages.lastIndex) item(R.string.doc_later, Icons.Outlined.ArrowDownward) { docs.change(list.move(setOf(i), i + 1)) }
                            if (page.number == 0) item(R.string.doc_edit, Icons.Outlined.Crop) { b.editing = i }
                            if (camera) item(R.string.doc_retake, Icons.Outlined.PhotoCamera) { docs.capture(i) }
                            item(R.string.doc_remove, Icons.Outlined.DeleteOutline) { docs.change(list.remove(setOf(i))) }
                        }
                    }
                }
            }
        }
    }) { side ->
        val wide = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.width.toDp() >= 700.dp }
        val more = @Composable { m: Modifier -> OutlinedButton({ docs.capture() }, m) { Text(stringResource(R.string.doc_more)) } }
        val save = @Composable { m: Modifier ->
            Button({ saving = pages }, m, enabled = pages.isNotEmpty()) {
                Text(stringResource(if (b.scan) R.string.install_done else R.string.doc_save))
            }
        }
        if (!side && wide && camera) Buttons(more, save)
        else {
            if (camera) more(Modifier.fillMaxWidth())
            save(Modifier.fillMaxWidth())
        }
    }
    saving?.let { output -> SaveBook(b, output, { saving = null }) { docs.write(it, output) } }
    if (position) SheetDialog({ position = false }) {
        var text by remember { mutableStateOf("") }
        val max = count - selected.size + 1
        OutlinedTextField(text, { text = it.filter(Char::isDigit).take(6) }, singleLine = true,
            label = { Text(stringResource(R.string.page_number, max)) }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
        val n = text.toIntOrNull()?.takeIf { it in 1..max }
        Action(R.string.ok, n != null) { position = false; docs.change(list.move(selected, n!! - 1)) }
        Action(R.string.cancel) { position = false }
    }
}
