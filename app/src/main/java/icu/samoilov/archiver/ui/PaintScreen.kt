@file:OptIn(ExperimentalMaterial3Api::class)

package icu.samoilov.archiver.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Undo
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import icu.samoilov.archiver.*
import icu.samoilov.archiver.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs
import androidx.compose.ui.graphics.drawscope.Stroke as Line2

private enum class Kind { Crop, Patch, Brush }

@Composable
internal fun PaintScreen(model: ArchiverModel, p: Painting, snackbar: @Composable () -> Unit) {
    var tool by remember { mutableStateOf(Kind.Patch) }
    var color by remember { mutableStateOf(Color.Black) }
    val picture by produceState<Result<ImageBitmap>?>(null, p) { value = withContext(Dispatchers.IO) { Preview.picture(p.file) }?.let { Result.success(it) } ?: Result.failure(Exception()) }
    Scaffold(topBar = {
        TopAppBar(title = { Text(stringResource(R.string.paint_title), maxLines = 1) },
            navigationIcon = { Tool(Icons.Outlined.Close, stringResource(R.string.cancel)) { model.back() } },
            actions = {
                IconButton(p::undo, enabled = p.changed) { Icon(Icons.AutoMirrored.Outlined.Undo, stringResource(R.string.doc_undo)) }
                TextButton({ model.savePainting(p) }, enabled = p.changed && picture?.isSuccess == true) { Text(stringResource(R.string.save)) }
            })
    }, bottomBar = {
        Bottom {
            Text(stringResource(when (tool) { Kind.Crop -> R.string.paint_crop_hint; Kind.Patch -> R.string.paint_patch_hint; Kind.Brush -> R.string.paint_brush_hint }),
                Modifier.fillMaxWidth().padding(bottom = 4.dp), textAlign = TextAlign.Center, style = MaterialTheme.typography.bodySmall)
            FlowRow(Modifier.fillMaxWidth(), Arrangement.Center, itemVerticalAlignment = Alignment.CenterVertically) {
                Tool(Icons.Outlined.Crop, stringResource(R.string.paint_crop), checked = tool == Kind.Crop) { tool = Kind.Crop }
                Tool(Icons.Outlined.Rectangle, stringResource(R.string.paint_patch), checked = tool == Kind.Patch) { tool = Kind.Patch }
                Tool(Icons.Outlined.Brush, stringResource(R.string.paint_brush), checked = tool == Kind.Brush) { tool = Kind.Brush }
                if (tool != Kind.Crop) for ((shade, name) in listOf(Color.Black to R.string.doc_black, Color.White to R.string.paint_white)) {
                    val label = stringResource(name)
                    FilterChip(color == shade, { color = shade }, { Text(label) }, Modifier.padding(start = 8.dp))
                }
            }
        }
    }, snackbarHost = snackbar) { padding ->
        Box(Modifier.padding(padding).fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainerHighest), Alignment.Center) {
            val image = picture?.getOrNull()
            if (image != null) Board(p, image, tool, color) else if (picture != null) Text(stringResource(R.string.no_picture)) else CircularProgressIndicator()
        }
    }
    if (p.leaving) AlertDialog({ p.leaving = false }, title = { Text(stringResource(R.string.drop_question)) },
        confirmButton = { TextButton({ model.dropPainting() }) { Text(stringResource(R.string.drop_changes)) } },
        dismissButton = { TextButton({ p.leaving = false }) { Text(stringResource(R.string.cancel)) } })
}

/** One finger draws, two bring closer and move. */
@Composable
private fun Board(p: Painting, image: ImageBitmap, tool: Kind, color: Color) = BoxWithConstraints(Modifier.fillMaxSize()) {
    val room = Size(constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat())
    // The handles of the frame need some room around the picture.
    val around = with(LocalDensity.current) { 32.dp.toPx() }
    val fit = minOf((room.width - around) / image.width, (room.height - around) / image.height).coerceAtLeast(.01f)
    var zoom by remember { mutableFloatStateOf(1f) }
    var shift by remember { mutableStateOf(Offset.Zero) }
    var drawing by remember { mutableStateOf<List<Offset>>(emptyList()) }
    var frame by remember { mutableStateOf<Rect?>(null) }
    val kind by rememberUpdatedState(tool)
    val shade by rememberUpdatedState(color)
    val size = Size(image.width * fit * zoom, image.height * fit * zoom)
    val corner = Offset((room.width - size.width) / 2 + shift.x, (room.height - size.height) / 2 + shift.y)
    val at by rememberUpdatedState(corner)
    val extent by rememberUpdatedState(size)
    fun place(o: Offset) = Offset(((o.x - at.x) / extent.width).coerceIn(0f, 1f), ((o.y - at.y) / extent.height).coerceIn(0f, 1f))
    val label = stringResource(R.string.paint)
    Canvas(Modifier.fillMaxSize().clipToBounds().semantics { contentDescription = label }.pointerInput(p, room) {
        awaitEachGesture {
            val down = awaitFirstDown()
            down.consume()
            var two = false
            val start = place(down.position)
            val old = p.now.crop
            // Which sides of the frame are under the finger. None of them: the whole frame moves.
            val reach = 32.dp.toPx()
            val edge = Rect(at.x + old.left * extent.width, at.y + old.top * extent.height, at.x + old.right * extent.width, at.y + old.bottom * extent.height)
            val sides = booleanArrayOf(abs(down.position.x - edge.left) < reach, abs(down.position.y - edge.top) < reach, abs(down.position.x - edge.right) < reach, abs(down.position.y - edge.bottom) < reach)
            val whole = sides.none { it }
            drawing = listOf(start)
            while (true) {
                val event = awaitPointerEvent()
                if (event.changes.count { it.pressed } > 1) {
                    two = true
                    drawing = emptyList()
                    frame = null
                    val centre = event.calculateCentroid(useCurrent = false)
                    if (centre != Offset.Unspecified) {
                        val next = (zoom * event.calculateZoom()).coerceIn(1f, 8f)
                        val by = next / zoom
                        val middle = Offset(room.width / 2, room.height / 2)
                        shift = if (next == 1f) Offset.Zero else (shift + middle - centre) * by + centre - middle + event.calculatePan()
                        zoom = next
                    }
                } else if (!two) {
                    val now = place(event.changes.first().position)
                    when (kind) {
                        Kind.Patch -> drawing = listOf(start, now)
                        Kind.Brush -> if (drawing.lastOrNull() != now) drawing = drawing + now
                        Kind.Crop -> frame = moved(old, sides, whole, now - start, now)
                    }
                }
                event.changes.forEach { it.consume() }
                if (event.changes.none { it.pressed }) break
            }
            if (!two) when (kind) {
                Kind.Patch -> area(drawing)?.let { p.add(Patch(it, shade.toArgb())) }
                Kind.Brush -> p.add(Stroke(drawing, brush(extent.width), shade.toArgb()))
                Kind.Crop -> frame?.let(p::crop)
            }
            drawing = emptyList()
            frame = null
        }
    }) {
        drawImage(image, dstOffset = IntOffset(corner.x.toInt(), corner.y.toInt()), dstSize = IntSize(size.width.toInt().coerceAtLeast(1), size.height.toInt().coerceAtLeast(1)))
        p.now.covers.forEach { cover(it, corner, size) }
        when (tool) {
            Kind.Patch -> area(drawing)?.let { cover(Patch(it, color.toArgb()), corner, size) }
            Kind.Brush -> if (drawing.isNotEmpty()) cover(Stroke(drawing, brush(size.width), color.toArgb()), corner, size)
            Kind.Crop -> {}
        }
        val crop = frame ?: p.now.crop
        val area = Rect(corner.x + crop.left * size.width, corner.y + crop.top * size.height, corner.x + crop.right * size.width, corner.y + crop.bottom * size.height)
        drawPath(Path().apply { fillType = PathFillType.EvenOdd; addRect(Rect(corner, size)); addRect(area) }, Color.Black.copy(alpha = .6f))
        if (tool == Kind.Crop) {
            drawRect(Color.White, area.topLeft, area.size, style = Line2(2.dp.toPx()))
            for (x in listOf(area.left, area.right)) for (y in listOf(area.top, area.bottom)) {
                drawCircle(Color.White, 9.dp.toPx(), Offset(x, y))
                drawCircle(Color(0xffb04722), 6.dp.toPx(), Offset(x, y))
            }
        }
    }
}

/** As wide as a finger on the screen, however close the picture is. */
private fun androidx.compose.ui.unit.Density.brush(width: Float) = 22.dp.toPx() / width

private fun area(points: List<Offset>): Rect? {
    if (points.size < 2) return null
    val (a, b) = points.first() to points.last()
    return Rect(minOf(a.x, b.x), minOf(a.y, b.y), maxOf(a.x, b.x), maxOf(a.y, b.y)).takeIf { it.width > .002f && it.height > .002f }
}

/** The frame after a finger has moved some of its sides, or all of it. */
internal fun moved(old: Rect, sides: BooleanArray, whole: Boolean, by: Offset, now: Offset, least: Float = .03f): Rect {
    if (whole) {
        val x = by.x.coerceIn(-old.left, 1 - old.right)
        val y = by.y.coerceIn(-old.top, 1 - old.bottom)
        return Rect(old.left + x, old.top + y, old.right + x, old.bottom + y)
    }
    // Of two sides close together only the nearer one in the way of the finger goes.
    val left = if (sides[0] && !(sides[2] && by.x > 0)) now.x.coerceIn(0f, old.right - least) else old.left
    val right = if (sides[2] && left == old.left) now.x.coerceIn(old.left + least, 1f) else old.right
    val top = if (sides[1] && !(sides[3] && by.y > 0)) now.y.coerceIn(0f, old.bottom - least) else old.top
    val bottom = if (sides[3] && top == old.top) now.y.coerceIn(old.top + least, 1f) else old.bottom
    return Rect(left, top, right, bottom)
}

private fun DrawScope.cover(cover: Cover, corner: Offset, size: Size) {
    fun at(p: Offset) = Offset(corner.x + p.x * size.width, corner.y + p.y * size.height)
    when (cover) {
        is Patch -> drawRect(Color(cover.color), at(cover.area.topLeft), Size(cover.area.width * size.width, cover.area.height * size.height))
        is Stroke -> {
            val width = cover.width * size.width
            if (cover.points.size == 1) drawCircle(Color(cover.color), width / 2, at(cover.points[0]))
            else drawPath(Path().apply { cover.points.forEachIndexed { i, p -> at(p).let { if (i == 0) moveTo(it.x, it.y) else lineTo(it.x, it.y) } } },
                Color(cover.color), style = Line2(width, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}
