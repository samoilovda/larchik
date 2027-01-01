package icu.samoilov.archiver.ui

import android.app.Activity
import android.content.ClipData
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Point
import android.text.TextPaint
import android.text.TextUtils
import android.view.DragEvent
import android.view.View
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.toAndroidDragEvent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import icu.samoilov.archiver.ArchiverModel
import icu.samoilov.archiver.Near
import icu.samoilov.archiver.Panel
import icu.samoilov.archiver.Storage
import icu.samoilov.archiver.Transfer
import icu.samoilov.archiver.destination
import icu.samoilov.archiver.accepts
import icu.samoilov.archiver.drag
import icu.samoilov.archiver.fitsShare
import icu.samoilov.archiver.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private class Label(view: View, text: String) : View.DragShadowBuilder() {
    private val dp = view.resources.displayMetrics.density
    private val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 16 * dp }
    private val label = TextUtils.ellipsize(text, paint, 230 * dp, TextUtils.TruncateAt.MIDDLE).toString()
    private val width = paint.measureText(label) + 32 * dp
    override fun onProvideShadowMetrics(size: Point, touch: Point) {
        size.set(width.toInt(), (64 * dp).toInt())
        touch.set(size.x / 2, size.y)
    }
    override fun onDrawShadow(canvas: Canvas) {
        paint.color = 0xff5c2110.toInt()
        canvas.drawRoundRect(0f, 0f, width, 40 * dp, 12 * dp, 12 * dp, paint)
        paint.color = android.graphics.Color.WHITE
        canvas.drawText(label, 16 * dp, 26 * dp, paint)
    }
}

private fun View.clip(transfer: Transfer) = runCatching {
    val files = transfer.exportable()
    if (files.isEmpty()) return@runCatching null
    val uris = files.map { Storage.shareable(context, it) }
    if (!fitsShare(uris.map { it.toString() })) return@runCatching null
    val types = files.map { Storage.mime(it.name) }.distinct().toTypedArray()
    ClipData("", types, ClipData.Item(uris.first())).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
}.getOrNull()

private fun View.start(transfer: Transfer, clip: ClipData?): Boolean {
    val count = transfer.paths.size
    val text = transfer.paths.singleOrNull()?.substringAfterLast('/') ?: resources.getQuantityString(R.plurals.files, count, count)
    val flags = if (clip == null) 0 else View.DRAG_FLAG_GLOBAL or View.DRAG_FLAG_GLOBAL_URI_READ
    return startDragAndDrop(clip ?: ClipData.newPlainText("", ""), Label(this, text), transfer, flags)
}

private fun DragEvent.external(activity: Activity, model: ArchiverModel, into: File): Boolean {
    val clip = clipData ?: return false
    if (clip.itemCount == 0) return false
    val uris = (0 until clip.itemCount).map {
        val item = clip.getItemAt(it)
        val uri = item.uri ?: return false
        if (item.intent != null || item.text != null || !Storage.foreign(uri.scheme, uri.authority, activity.packageName + ".files")) return false
        uri
    }
    val access = try { activity.requestDragAndDropPermissions(this) } catch (_: SecurityException) { null } ?: return false
    model.actions.importFiles(uris, into) { access.release() }
    return true
}

private class Drop(val transfer: Transfer, val folder: File, val point: Offset)

internal class Drag(private val model: ArchiverModel, private val panel: Panel, private val activity: Activity?) : DragAndDropTarget {
    var bounds = Rect.Zero
    var list = Rect.Zero
    var state: ScrollableState? = null
    var target by mutableStateOf<File?>(null)
        private set
    var speed by mutableFloatStateOf(0f)
        private set
    private var pending by mutableStateOf<Drop?>(null)
    private var point = Offset.Zero
    private var source: Transfer? = null

    fun Modifier.track(state: ScrollableState) = onGloballyPositioned {
        list = it.boundsInRoot()
        this@Drag.state = state
    }

    private fun hit(at: Offset): String? {
        if (at !in list) return null
        val y = at.y - list.top
        val x = at.x - list.left
        return when (val rows = state) {
            is LazyListState -> rows.layoutInfo.visibleItemsInfo.firstOrNull { y >= it.offset && y < it.offset + it.size }?.key
            is LazyGridState -> rows.layoutInfo.visibleItemsInfo.firstOrNull {
                y >= it.offset.y && y < it.offset.y + it.size.height && x >= it.offset.x && x < it.offset.x + it.size.width
            }?.key
            else -> null
        } as? String
    }

    private fun directory(file: File) = (panel.search?.info ?: panel.page.info)[file]?.folder ?: model.folders.cards.any { it.folder == file }

    // Observe before clickable consumes the long press. A scroll before the timeout belongs to the list.
    fun Modifier.source(view: View, scope: CoroutineScope) = pointerInput(this@Drag) {
        awaitEachGesture {
            val down = awaitFirstDown(false, PointerEventPass.Initial)
            if (currentEvent.buttons.isSecondaryPressed || currentEvent.keyboardModifiers.isCtrlPressed || currentEvent.keyboardModifiers.isShiftPressed) return@awaitEachGesture
            val path = hit(down.position + bounds.topLeft) ?: return@awaitEachGesture
            if (panel.archive == null && File(path) !in (panel.search?.info ?: panel.page.info)) return@awaitEachGesture
            val archive = panel.archive
            val folder = panel.folder
            val selection = panel.selected
            val search = panel.search
            val slop = viewConfiguration.touchSlop
            val cancelled = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                while (true) {
                    val change = awaitPointerEvent(PointerEventPass.Initial).changes.singleOrNull()
                    if (change == null || !change.pressed || (change.position - down.position).getDistance() > slop) break
                }
                true
            }
            if (cancelled != null) return@awaitEachGesture
            while (true) {
                val change = awaitPointerEvent(PointerEventPass.Initial).changes.singleOrNull() ?: break
                if (!change.pressed) break
                if ((change.position - down.position).getDistance() > slop) {
                    if (panel.archive !== archive || panel.folder != folder || panel.search !== search || model.busy != null) break
                    change.consume()
                    panel.selected = selection
                    val transfer = panel.drag(path)
                    scope.launch {
                        val clip = withContext(Dispatchers.IO) { view.clip(transfer) }
                        if (panel.archive === archive && panel.folder == folder && panel.search === search && model.busy == null)
                            if (view.start(transfer, clip) && transfer.archive == null && model.link.near.status == Near.Status.Ready) model.link.held = transfer
                    }
                    break
                }
            }
        }
    }

    fun highlight() {
        val row = hit(point)?.let(::File)
        target = if (panel.accepts(source)) panel.archive?.source else panel.destination(source, row, row != null && directory(row))
    }

    override fun onMoved(event: DragAndDropEvent) {
        val drag = event.toAndroidDragEvent()
        point = Offset(drag.x, drag.y)
        source = drag.localState as? Transfer
        Dock.over = if (model.link.held == null) null else Dock.hit(point)
        if (Dock.over != null) { target = null; speed = 0f; return }
        highlight()
        val edge = minOf(0.2f * list.height, 100f)
        speed = when {
            point !in list -> 0f
            point.y < list.top + edge -> -edge / 5
            point.y > list.bottom - edge -> edge / 5
            else -> 0f
        }
    }

    private fun clear() { source = null; speed = 0f; target = null; Dock.over = null }
    override fun onExited(event: DragAndDropEvent) = clear()
    override fun onEnded(event: DragAndDropEvent) { clear(); model.link.held = null }

    override fun onDrop(event: DragAndDropEvent): Boolean {
        if (model.busy != null || model.askPassword != null) return false
        onMoved(event)
        Dock.over?.let { id ->
            val peer = model.link.near.peers.find { it.id == id } ?: return false
            model.link.send(peer, source?.files ?: return false, seen = false)
            return true
        }
        if (panel.accepts(source)) { model.making.addAcross(source!!, panel); return true }
        val into = target ?: return false
        val drag = event.toAndroidDragEvent()
        if (drag.localState == null) return drag.external(activity ?: return false, model, into)
        pending = Drop(source ?: return false, into, point - bounds.topLeft)
        return true
    }

    @Composable
    fun Menu() {
        val drop = pending ?: return
        val anchor = IntOffset(drop.point.x.toInt(), drop.point.y.toInt())
        fun put(copy: Boolean) {
            pending = null
            model.actions.put(drop.transfer.files, drop.folder, copy, drop.transfer.from)
        }
        Box(Modifier.offset { anchor }) {
            DropdownMenu(true, { pending = null }) {
                if (drop.transfer.archive == null) {
                    DropdownMenuItem({ Text(stringResource(R.string.move)) }, { put(false) })
                    DropdownMenuItem({ Text(stringResource(R.string.copy)) }, { put(true) })
                } else DropdownMenuItem({ Text(stringResource(R.string.extract_here)) }, {
                    pending = null
                    model.extracting.unpackInto(drop.transfer, drop.folder)
                })
                DropdownMenuItem({ Text(stringResource(R.string.cancel)) }, { pending = null })
            }
        }
    }
}

@Composable
internal fun DragArea(model: ArchiverModel, panel: Panel, modifier: Modifier, content: @Composable (Drag) -> Unit) {
    val activity = LocalActivity.current
    val drag = remember(panel, activity) { Drag(model, panel, activity) }
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    val speed = drag.speed
    LaunchedEffect(speed) {
        while (speed != 0f) {
            withFrameNanos { }
            val list = drag.state ?: break
            if (drag.speed != speed || list.scrollBy(speed) == 0f) break
            drag.highlight()
        }
    }
    val enabled = !panel.choosing && model.actions.carried == null
    val input = if (!enabled) Modifier else with(drag) {
        Modifier.onGloballyPositioned { bounds = it.boundsInRoot() }.source(view, scope)
            .dragAndDropTarget({
                val event = it.toAndroidDragEvent()
                model.busy == null && (panel.accepts(event.localState as? Transfer) || panel.archive == null && (event.localState is Transfer ||
                    event.localState == null && event.clipDescription?.hasMimeType("*/*") == true))
            }, drag)
    }
    Box(modifier.then(input).then(if (drag.target != null && (drag.target == panel.folder || drag.target == panel.archive?.source)) Modifier.border(3.dp, MaterialTheme.colorScheme.tertiary) else Modifier)) {
        content(drag)
        drag.Menu()
    }
}
