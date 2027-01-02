package icu.samoilov.archiver.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.activity.BackEventCompat
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.GraphicsContext
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.platform.LocalGraphicsContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * One screen of the app, for the way from one to another.
 * @property depth how far from the first screen: deeper comes in, less deep is a way back
 * @property back the key of the screen that going back leads to, null when it is the one we came from
 * @property frame the lists share one frame, which changes at once: there is no picture of the one before to move
 * @property web a WebView is gone as soon as its screen is, and would fade away as an empty page
 * @property still a video has a window of its own, which cannot fade or shrink
 */
internal data class Spot(val key: Any, val depth: Int, val back: Any? = null, val frame: Boolean = false, val web: Boolean = false, val still: Boolean = false)

/** The screens behind the one on show, each with its last picture. */
internal class Trail<T>(private val drop: (T) -> Unit) {
    private val behind = ArrayDeque<Pair<Spot, T>>()

    /** What going back leads to, when there is a picture of it. */
    fun under(now: Spot): T? = behind.lastOrNull()?.takeIf { now.back == null || it.first.key == now.back }?.second

    /** @return true for a way deeper, false for a way back, null for a change on the same level. [picture] belongs to the trail only after a way deeper. */
    fun turn(from: Spot, picture: T, to: Spot): Boolean? {
        if (behind.any { it.first.key == to.key }) {
            while (true) { val (place, old) = behind.removeLast(); drop(old); if (place.key == to.key) return false }
        }
        if (to.depth == from.depth) return null
        if (to.depth < from.depth) {
            while (behind.isNotEmpty() && behind.last().first.depth >= to.depth) drop(behind.removeLast().second)
            return false
        }
        behind.addLast(from to picture)
        if (behind.size > KEEP) drop(behind.removeFirst().second)
        return true
    }

    fun clear() { behind.forEach { drop(it.second) }; behind.clear() }
    private companion object { const val KEEP = 12 }
}

/** How far the gesture has come, and from which edge. */
private class Pull { var part by mutableFloatStateOf(0f); var left by mutableStateOf(true) }

private class Shot { var image: ImageBitmap? = null }

/**
 * Screens come and go as pictures of their last look. So nothing of a closed screen goes on living for the sake of the movement:
 * its document is closed and its files may be gone.
 */
private class Pictures(private val context: GraphicsContext) {
    var spot: Spot? = null
    var now: GraphicsLayer = context.createGraphicsLayer()
    var old: GraphicsLayer? = null
    /** What [old] is to be kept as. A layer that is not drawn forgets what was in it. */
    private var shot: Shot? = null
    val pending get() = shot != null
    private val kept = ArrayDeque<Shot>()
    val trail = Trail<Shot> { it.image = null; kept.remove(it) }
    var deeper: Boolean? = null
    /** There is no picture of the old one: only the new one moves. */
    var slide = false
    var pulled = 0f
    var fromLeft = true

    fun turn(to: Spot) {
        val from = spot
        spot = to
        if (from == null || from.key == to.key) return
        settle()
        val next = Shot()
        deeper = trail.turn(from, next, to)
        slide = from.frame && to.frame || from.web && !to.still
        if (slide || from.still || to.still) return
        old = now
        if (deeper == true) shot = next
        now = context.createGraphicsLayer()
    }

    suspend fun keep() {
        val to = shot ?: return
        val from = old ?: return
        shot = null
        to.image = from.toImageBitmap()
        kept.addLast(to)
        while (kept.size > KEEP) kept.removeFirst().image = null
    }

    fun settle() {
        slide = false
        context.releaseGraphicsLayer(old ?: return)
        old = null
        shot = null
    }

    fun close() { settle(); trail.clear(); context.releaseGraphicsLayer(now) }
    /** Each is as large as the screen. */
    private companion object { const val KEEP = 3 }
}

private fun DrawScope.put(layer: GraphicsLayer, alpha: Float = 1f, scale: Float = 1f, x: Float = 0f, corner: Float = 0f) {
    layer.alpha = alpha
    layer.scaleX = scale
    layer.scaleY = scale
    layer.translationX = x
    if (corner > 0) layer.setRoundRectOutline(Offset.Zero, Size.Unspecified, corner) else layer.setRectOutline()
    layer.clip = corner > 0
    drawLayer(layer)
}

/**
 * Moves between the screens, and shows under the finger where the back gesture leads.
 * @param enabled the gesture is ours
 * @param moves it leads to another screen, and not only drops a choice or closes a search
 */
@Composable
internal fun Stage(place: Spot, enabled: Boolean, moves: Boolean, modifier: Modifier = Modifier, back: () -> Unit, content: @Composable () -> Unit) {
    val context = LocalGraphicsContext.current
    val colors = MaterialTheme.colorScheme
    // Other colours make all the old pictures wrong.
    val pictures = remember(context, colors) { Pictures(context) }
    DisposableEffect(pictures) { onDispose { pictures.close() } }
    val first = remember(pictures) { place.key }
    val enter = remember(pictures, place.key) { Animatable(if (place.key == first) 1f else 0f) }
    LaunchedEffect(enter) {
        // The first frame puts the old screen aside.
        withFrameNanos {}
        withFrameNanos {}
        try { pictures.keep() } catch (e: CancellationException) { throw e } catch (_: Exception) {}
    }
    LaunchedEffect(enter) { enter.animateTo(1f, tween(if (pictures.deeper == false) 180 else 220, easing = FastOutSlowInEasing)) }
    val pull = remember(pictures, place.key) { Pull() }
    val scope = rememberCoroutineScope()
    val goes by rememberUpdatedState(moves && !place.still)
    suspend fun Pull.letGo() = animate(part, 0f) { value, _ -> part = value }
    PredictiveBackHandler(enabled) { events ->
        try {
            events.collect { if (goes) { pull.left = it.swipeEdge != BackEventCompat.EDGE_RIGHT; pull.part = it.progress } }
        } catch (e: CancellationException) {
            scope.launch { pull.letGo() }
            throw e
        }
        back()
        // A folder takes a moment to read, and until then this screen stays where the finger left it.
        if (pull.part > 0) scope.launch { delay(HOLD + 100); pull.letGo() }
    }
    Box(modifier.fillMaxSize().drawWithContent {
        pictures.turn(place)
        if (place.still) { drawContent(); return@drawWithContent }
        val now = pictures.now
        now.record { this@drawWithContent.drawContent() }
        val shift = size.width * .06f
        val corner = 24.dp.toPx()
        val old = pictures.old
        val t = enter.value
        // With animations off there is no movement, but the picture is still to be taken.
        if (old != null && (t < 1f || pictures.pending)) {
            if (pictures.deeper == false) {
                put(now)
                val sign = if (pictures.fromLeft) 1 else -1
                put(old, 1 - t, 1 - .1f * pictures.pulled, sign * shift * (pictures.pulled * .6f + t), corner * pictures.pulled)
            } else {
                put(old)
                put(now, t, x = if (pictures.deeper == true) (1 - t) * shift else 0f)
            }
            return@drawWithContent
        }
        if (pictures.slide && t < 1f) {
            drawRect(colors.surface)
            put(now, x = (if (pictures.deeper == false) -1 else 1) * (1 - t) * shift)
            return@drawWithContent
        }
        pictures.settle()
        val part = pull.part
        pictures.pulled = part
        pictures.fromLeft = pull.left
        if (part > 0f) {
            val under = pictures.trail.under(place)?.image?.takeIf { it.width == now.size.width }
            if (under != null) drawImage(under) else drawRect(colors.surfaceContainerHighest)
            drawRect(Color.Black, alpha = .32f * (1 - part))
            put(now, scale = 1 - .1f * part, x = (if (pull.left) 1 else -1) * shift * .6f * part, corner = corner * part)
        } else put(now)
    }) { content() }
}
