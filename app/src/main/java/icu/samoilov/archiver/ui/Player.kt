package icu.samoilov.archiver.ui

import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LocalLifecycleOwner
import icu.samoilov.archiver.*
import icu.samoilov.archiver.R
import java.text.NumberFormat

@Composable
internal fun PlayerScreen(model: ArchiverModel, view: Playback, snackbar: @Composable () -> Unit) = key(view.item) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val p = remember { Player(model, view, context, lifecycle) }
    val keys = LocalKeys.current
    DisposableEffect(p) {
        p.listen(context)
        keys.player = {
            when (it) {
                Command.Toggle -> p.toggle()
                Command.Left -> p.jump(-10)
                Command.Right -> p.jump(10)
                Command.Up -> p.skip(-1)
                Command.Down -> p.skip(1)
                else -> Unit
            }
        }
        onDispose { keys.player = null; p.close(context) }
    }
    LaunchedEffect(p) { p.prepare() }
    val video = view.video && !p.failed
    var bars by remember { mutableStateOf(true) }
    val visible = !video || bars || !p.ready
    if (video && !visible) LightIcons()
    Surface(Modifier.fillMaxSize(), color = if (video) Color.Black else MaterialTheme.colorScheme.surface) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val low = maxHeight < 480.dp && maxWidth > maxHeight
            val panel = minOf(320.dp, maxWidth / 2)
            if (video) Movie(p) { bars = !bars }
            if (visible) Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))) {
                Bar(p.item.name, { model.back() }) { Actions(model, p.item) }
                when {
                    p.failed -> Column(Modifier.fillMaxSize().navigationBarsPadding().verticalScroll(rememberScrollState()).padding(20.dp),
                        Arrangement.spacedBy(16.dp, Alignment.CenterVertically), Alignment.CenterHorizontally) {
                        Text(stringResource(R.string.cannot_play))
                        Button({ model.openOutside(p.item) }, Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.open_outside)) }
                    }
                    !p.ready -> Box(Modifier.fillMaxSize(), Alignment.Center) { CircularProgressIndicator() }
                    low -> Row(Modifier.fillMaxSize().navigationBarsPadding(), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f)) { if (!video) Album(p) }
                        Controls(p, Modifier.width(panel))
                    }
                    else -> {
                        Box(Modifier.weight(1f)) { if (!video) Album(p) }
                        Controls(p, Modifier.align(Alignment.CenterHorizontally).widthIn(max = 600.dp).navigationBarsPadding())
                    }
                }
            }
            Box(Modifier.align(Alignment.BottomCenter).navigationBarsPadding()) { snackbar() }
        }
    }
}

@Composable
private fun Movie(p: Player, toggle: () -> Unit) {
    val label = stringResource(R.string.show_buttons)
    Box(Modifier.fillMaxSize().semantics { onClick(label) { toggle(); true } }.pointerInput(p) {
        detectTapGestures(onTap = { toggle() }, onDoubleTap = { p.jump(if (it.x < size.width / 2) -10 else 10) })
    }, Alignment.Center) {
        AndroidView(factory = { context ->
            SurfaceView(context).apply {
                holder.addCallback(object : SurfaceHolder.Callback {
                    override fun surfaceCreated(holder: SurfaceHolder) = p.display(holder)
                    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
                    override fun surfaceDestroyed(holder: SurfaceHolder) = p.display(null)
                })
            }
        }, modifier = Modifier.aspectRatio(p.ratio), update = { it.keepScreenOn = p.playing })
    }
}

@Composable
private fun Album(p: Player) {
    Column(Modifier.fillMaxSize().padding(16.dp), Arrangement.Center, Alignment.CenterHorizontally) {
        p.cover?.let { Image(it, null, Modifier.weight(1f, false).fillMaxWidth().padding(bottom = 12.dp)) }
        Text(p.title?.takeIf { it.isNotBlank() } ?: p.item.name, style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
        p.artist?.let { Text(it, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis) }
    }
}

private fun time(ms: Int): String {
    val s = ms / 1000
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}

@Composable
private fun Controls(p: Player, modifier: Modifier) {
    val view = p.view
    val speeds = listOf(1f, 1.25f, 1.5f, 2f)
    Surface(modifier, color = MaterialTheme.colorScheme.surface.copy(alpha = if (view.video) .9f else 1f),
        contentColor = MaterialTheme.colorScheme.onSurface) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            var drag by remember { mutableStateOf<Float?>(null) }
            val at = drag ?: p.position.toFloat()
            val elapsed = time(at.toInt())
            val total = time(p.duration)
            val seek = stringResource(R.string.player_seek)
            Slider(at, { drag = it }, Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics {
                contentDescription = seek
                stateDescription = "$elapsed / $total"
            }, enabled = p.duration > 0, valueRange = 0f..maxOf(1, p.duration).toFloat(),
                onValueChangeFinished = { drag?.let { p.seek(it.toInt()) }; drag = null })
            FlowRow(Modifier.fillMaxWidth().padding(horizontal = 8.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(elapsed, style = MaterialTheme.typography.bodySmall)
                Text(total, style = MaterialTheme.typography.bodySmall)
            }
            val state = stringResource(if (p.playing) R.string.playing_now else R.string.player_paused)
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, itemVerticalAlignment = Alignment.CenterVertically) {
                IconButton({ p.skip(-1) }, enabled = view.at > 0 && !view.changing) { Icon(Icons.Outlined.SkipPrevious, stringResource(R.string.player_previous)) }
                Tool(Icons.Outlined.Replay10, stringResource(R.string.back_ten)) { p.jump(-10) }
                FilledIconButton(p::toggle, Modifier.size(56.dp).semantics { stateDescription = state }) {
                    if (p.playing) Icon(Icons.Outlined.Pause, stringResource(R.string.player_pause))
                    else Icon(Icons.Outlined.PlayArrow, stringResource(R.string.player_play))
                }
                Tool(Icons.Outlined.Forward30, stringResource(R.string.forward_thirty)) { p.jump(30) }
                IconButton({ p.skip(1) }, enabled = view.at < view.items.lastIndex && !view.changing) { Icon(Icons.Outlined.SkipNext, stringResource(R.string.player_next)) }
            }
            val speed = stringResource(R.string.player_speed)
            val format = NumberFormat.getNumberInstance()
            FlowRow(Modifier.fillMaxWidth().semantics { contentDescription = speed }, horizontalArrangement = Arrangement.Center) {
                for (value in speeds) {
                    val chosen = value == view.speed
                    val label = stringResource(R.string.speed_value, format.format(value))
                    TextButton({ p.speed(value) }, Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).semantics { selected = chosen },
                        colors = if (chosen) ButtonDefaults.filledTonalButtonColors() else ButtonDefaults.textButtonColors(),
                        contentPadding = PaddingValues(horizontal = 6.dp)) { Text(label) }
                }
            }
        }
    }
}
