package icu.samoilov.archiver.ui

import android.os.SystemClock
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.QueueMusic
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import icu.samoilov.archiver.*
import icu.samoilov.archiver.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.text.NumberFormat

@Composable
internal fun PlayerScreen(model: ArchiverModel, view: Playback, snackbar: @Composable () -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var taken by remember { mutableStateOf(false) }
    LaunchedEffect(view, lifecycle) {
        // After a long pause behind other apps there may be no player any more.
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            if (view.folder != null && view.fromArchive == null && view.item.entry != null) {
                view.archive = model.archive
                view.fromArchive = { model.skip(view, it) }
            }
            view.origin = model.documents.origins[view.source]
            Sound.take(view)
            taken = true
        }
    }
    DisposableEffect(view, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP && view.video && !Sound.videoBehind && Sound.view === view) Sound.player?.pause()
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    // It stays open when the track changes.
    val list = remember { mutableStateOf(false) }
    val p = Sound.player?.takeIf { it.view === view }
    if (p == null) Surface(Modifier.fillMaxSize(), color = if (view.video) Color.Black else MaterialTheme.colorScheme.surface) {
        // Closed from the shade while this screen was open.
        if (taken) Column {
            Bar(view.item.name, { model.back() })
            Box(Modifier.fillMaxSize(), Alignment.Center) {
                FilledIconButton({ view.play = true; Sound.take(view) }, Modifier.size(56.dp)) { Icon(Icons.Outlined.PlayArrow, stringResource(R.string.player_play)) }
            }
        }
    }
    else if (view.video) key(p) { PlayerScreen(model, view, p, list, snackbar) }
    // The queue, the search in it and the equalizer stay as they are from track to track.
    else PlayerScreen(model, view, p, list, snackbar)
}

@Composable
private fun PlayerScreen(model: ArchiverModel, view: Playback, p: Player, list: MutableState<Boolean>, snackbar: @Composable () -> Unit) {
    var asked by list
    val keys = LocalKeys.current
    DisposableEffect(p) {
        keys.player = {
            when (it) {
                Command.Toggle -> p.toggle()
                Command.Left -> p.jump(-10)
                Command.Right -> p.jump(10)
                Command.Up -> Sound.skip(-1)
                Command.Down -> Sound.skip(1)
                else -> Unit
            }
        }
        onDispose { keys.player = null }
    }
    val video = view.video && !p.failed
    var tuning by remember { mutableStateOf(false) }
    if (tuning) ToneSheet { tuning = false }
    var bars by remember { mutableStateOf(true) }
    val visible = !video || bars || !p.ready
    if (video && !visible) LightIcons()
    Surface(Modifier.fillMaxSize(), color = if (video) Color.Black else MaterialTheme.colorScheme.surface) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val low = maxHeight < 480.dp && maxWidth > maxHeight
            val panel = minOf(320.dp, maxWidth / 2)
            // On a tablet on its side the player and what comes next have room beside each other.
            val side = !video && !low && view.top != null && view.items.size > 1 && maxWidth >= 840.dp && maxWidth > maxHeight
            val listing = asked && !side
            if (video) Movie(p) { bars = !bars }
            if (visible) Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))) {
                Bar(if (listing) stringResource(R.string.queue) else p.item.name, { if (listing) asked = false else model.back() }) {
                    if (!view.video) {
                        Tool(Icons.Outlined.Tune, stringResource(R.string.tone)) { Sound.guess(); tuning = true }
                        Sleep()
                    }
                    Actions(model, p.item)
                }
                when {
                    p.failed -> Column(Modifier.fillMaxSize().navigationBarsPadding().verticalScroll(rememberScrollState()).padding(20.dp),
                        Arrangement.spacedBy(16.dp, Alignment.CenterVertically), Alignment.CenterHorizontally) {
                        Text(stringResource(R.string.cannot_play))
                        Button({ model.showing.openOutside(p.item) }, Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.open_outside)) }
                    }
                    video && !p.ready -> Box(Modifier.fillMaxSize(), Alignment.Center) { CircularProgressIndicator() }
                    side -> Row(Modifier.fillMaxSize().navigationBarsPadding()) {
                        Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                            Box(Modifier.weight(1f)) { Album(p) }
                            Buttons(p, false, Modifier.widthIn(max = 600.dp), null)
                        }
                        Queue(view, Modifier.weight(1f), null)
                    }
                    low -> Row(Modifier.fillMaxSize().navigationBarsPadding(), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f)) { if (listing) Queue(view, Modifier) { asked = false } else if (!video) Album(p) }
                        if (video) Controls(p, Modifier.width(panel)) else Buttons(p, listing, Modifier.width(panel)) { asked = !listing }
                    }
                    else -> {
                        Box(Modifier.weight(1f)) { if (listing) Queue(view, Modifier) { asked = false } else if (!video) Album(p) }
                        val below = Modifier.align(Alignment.CenterHorizontally).widthIn(max = 600.dp).navigationBarsPadding()
                        if (!video) Buttons(p, listing, below) { asked = !listing }
                        else Controls(p, Modifier.align(Alignment.CenterHorizontally).widthIn(max = 600.dp).navigationBarsPadding())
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
        val cover = p.cover
        if (cover != null) Image(cover, null, Modifier.weight(1f, false).padding(bottom = 16.dp).sizeIn(maxWidth = 560.dp, maxHeight = 560.dp).aspectRatio(cover.width / cover.height.coerceAtLeast(1).toFloat()))
        else Box(Modifier.weight(1f, false).padding(bottom = 16.dp).sizeIn(maxWidth = 280.dp, maxHeight = 280.dp).aspectRatio(1f).background(MaterialTheme.colorScheme.surfaceVariant), Alignment.Center) {
            Icon(Icons.Outlined.MusicNote, null, Modifier.size(72.dp), MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text(p.name, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
        p.artist?.let { Text(it, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis) }
    }
}

internal fun time(ms: Int): String {
    val s = ms / 1000
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}

@Composable
private fun Controls(p: Player, modifier: Modifier) {
    val view = p.view
    val speeds = listOf(1f, 1.25f, 1.5f, 2f)
    Surface(modifier, color = MaterialTheme.colorScheme.surface.copy(alpha = .9f),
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
                IconButton({ Sound.skip(-1) }, enabled = view.next(view.at, -1) != null && !view.changing) { Icon(Icons.Outlined.SkipPrevious, stringResource(R.string.player_previous)) }
                Tool(Icons.Outlined.Replay10, stringResource(R.string.back_ten)) { p.jump(-10) }
                FilledIconButton(p::toggle, Modifier.size(56.dp).semantics { stateDescription = state }) {
                    if (p.playing) Icon(Icons.Outlined.Pause, stringResource(R.string.player_pause))
                    else Icon(Icons.Outlined.PlayArrow, stringResource(R.string.player_play))
                }
                Tool(Icons.Outlined.Forward30, stringResource(R.string.forward_thirty)) { p.jump(30) }
                IconButton({ Sound.skip(1) }, enabled = view.next(view.at, 1) != null && !view.changing) { Icon(Icons.Outlined.SkipNext, stringResource(R.string.player_next)) }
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
            FlowRow(Modifier.fillMaxWidth().padding(bottom = 4.dp), horizontalArrangement = Arrangement.Center) {
                Tool(Icons.Outlined.Headphones, stringResource(R.string.video_behind), checked = Sound.videoBehind) { Sound.behind(!Sound.videoBehind) }
                Sleep()
            }
            if (view.items.size > 1) Text(stringResource(R.string.one_of, view.at + 1, view.items.size), Modifier.padding(bottom = 8.dp),
                style = MaterialTheme.typography.bodySmall)
        }
    }
}

/** For sound alone: what is pressed most is the largest and the lowest. */
@Composable
private fun Buttons(p: Player, listing: Boolean, modifier: Modifier, list: (() -> Unit)?) {
    val view = p.view
    Column(modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        key(p) { WaveSlider(p) }
        if (!listing) FlowRow(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, itemVerticalAlignment = Alignment.CenterVertically) {
            Tool(Icons.Outlined.Replay10, stringResource(R.string.back_ten)) { p.jump(-10) }
            Speed(p)
            val inner by key(view.top) { produceState(view.deep) {
                value = withContext(Dispatchers.IO) { view.top?.listFiles { it -> it.isDirectory && !it.name.startsWith(".") }?.isNotEmpty() == true }
            } }
            if (view.top != null && (inner || view.deep)) Tool(Icons.Outlined.AccountTree, stringResource(R.string.player_deep), checked = view.deep) { Sound.deep() }
            Tool(Icons.Outlined.Forward30, stringResource(R.string.forward_thirty)) { p.jump(30) }
        }
        val state = stringResource(if (p.playing) R.string.playing_now else R.string.player_paused)
        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), Arrangement.SpaceBetween, Alignment.CenterVertically) {
            Tool(Icons.Outlined.Shuffle, stringResource(R.string.player_shuffle), checked = view.shuffled) { Sound.shuffle() }
            IconButton({ Sound.skip(-1) }, enabled = view.next(view.at, -1) != null && !view.changing) { Icon(Icons.Outlined.SkipPrevious, stringResource(R.string.player_previous), Modifier.size(32.dp)) }
            FilledIconButton(p::toggle, Modifier.size(72.dp).semantics { stateDescription = state }) {
                if (p.playing) Icon(Icons.Outlined.Pause, stringResource(R.string.player_pause), Modifier.size(36.dp))
                else Icon(Icons.Outlined.PlayArrow, stringResource(R.string.player_play), Modifier.size(36.dp))
            }
            IconButton({ Sound.skip(1) }, enabled = view.next(view.at, 1) != null && !view.changing) { Icon(Icons.Outlined.SkipNext, stringResource(R.string.player_next), Modifier.size(32.dp)) }
            val again = stringResource(when (view.repeat) { Sound.Repeat.Off -> R.string.repeat_off; Sound.Repeat.All -> R.string.repeat_all; Sound.Repeat.One -> R.string.repeat_one })
            Tool(if (view.repeat == Sound.Repeat.One) Icons.Outlined.RepeatOne else Icons.Outlined.Repeat, again, checked = view.repeat != Sound.Repeat.Off) { Sound.repeat() }
        }
        // What is in an archive is taken out one by one: there is no going to any of them.
        if (view.items.size > 1) {
            val place = stringResource(R.string.one_of, view.place + 1, view.items.size)
            if (view.top == null || list == null) Text(place, Modifier.padding(bottom = 8.dp), style = MaterialTheme.typography.bodySmall)
            else TextButton(list, Modifier.heightIn(min = 48.dp)) {
                Icon(if (listing) Icons.Outlined.KeyboardArrowDown else Icons.AutoMirrored.Outlined.QueueMusic, stringResource(R.string.queue), Modifier.padding(end = 8.dp))
                Text(place)
            }
        }
    }
}

@Composable
private fun Speed(p: Player) {
    var open by remember { mutableStateOf(false) }
    val format = NumberFormat.getNumberInstance()
    val speed = stringResource(R.string.player_speed)
    Box {
        val now = stringResource(R.string.speed_value, format.format(p.view.speed))
        TextButton({ open = true }, Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).semantics { contentDescription = speed; stateDescription = now }) { Text(now) }
        DropdownMenu(open, { open = false }) {
            for (value in listOf(1f, 1.25f, 1.5f, 2f)) DropdownMenuItem({ Text(stringResource(R.string.speed_value, format.format(value))) }, { open = false; p.speed(value) })
        }
    }
}

/** The loud and the quiet places of the track, which is also where to drag. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun WaveSlider(p: Player) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val wave by produceState(Wave.ready(p.view.source), p) {
        // With the screen off nobody sees it.
        if (value == null) lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { if (value == null) value = Wave.of(p.view.source) }
    }
    var drag by remember { mutableStateOf<Float?>(null) }
    val at = drag ?: p.position.toFloat()
    val elapsed = time(at.toInt())
    val total = time(p.duration)
    val seek = stringResource(R.string.player_seek)
    val done = MaterialTheme.colorScheme.primary
    val ahead = MaterialTheme.colorScheme.outlineVariant
    Slider(at, { drag = it }, Modifier.fillMaxWidth().semantics {
        contentDescription = seek
        stateDescription = "$elapsed / $total"
    }, enabled = p.duration > 0, valueRange = 0f..maxOf(1, p.duration).toFloat(),
        onValueChangeFinished = { drag?.let { p.seek(it.toInt()) }; drag = null },
        thumb = { Spacer(Modifier.size(1.dp, 56.dp)) },
        track = { state ->
            val right = androidx.compose.ui.platform.LocalLayoutDirection.current == androidx.compose.ui.unit.LayoutDirection.Rtl
            Canvas(Modifier.fillMaxWidth().height(56.dp)) {
                val part = state.value / state.valueRange.endInclusive
                val step = size.width / Wave.BARS
                for (i in 0 until Wave.BARS) {
                    val high = maxOf(3.dp.toPx(), (wave?.get(i) ?: 0f) * size.height)
                    val place = if (right) Wave.BARS - 1 - i else i
                    drawRoundRect(if (i < part * Wave.BARS) done else ahead, Offset(place * step, (size.height - high) / 2), Size(step * .7f, high), CornerRadius(step / 3))
                }
            }
        })
    Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
        Text(elapsed, style = MaterialTheme.typography.bodySmall)
        Text(total, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun Sleep() {
    var open by remember { mutableStateOf(false) }
    val at = Sound.sleepAt
    val left by produceState(0L, at) { while (at != null) { value = ((at - SystemClock.elapsedRealtime()) / 60_000 + 1).coerceAtLeast(1); delay(1000) } }
    Box {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Tool(Icons.Outlined.Bedtime, stringResource(R.string.sleep_timer), checked = at != null || Sound.sleepAfter) { open = true }
            if (at != null) Text(stringResource(R.string.minutes, left), style = MaterialTheme.typography.bodySmall)
        }
        DropdownMenu(open, { open = false }) {
            if (at != null || Sound.sleepAfter) DropdownMenuItem({ Text(stringResource(R.string.sleep_off)) }, { open = false; Sound.sleep(null) })
            for (minutes in listOf(15, 30, 45, 60, 90)) DropdownMenuItem({ Text(stringResource(R.string.minutes, minutes)) }, { open = false; Sound.sleep(minutes) })
            DropdownMenuItem({ Text(stringResource(R.string.sleep_track)) }, { open = false; Sound.sleep(0) })
        }
    }
}

/** What sounds now stays at hand below the lists. */
@Composable
internal fun SoundBar(model: ArchiverModel, home: Boolean) {
    val p = Sound.player?.takeIf { it.view.folder == null && !it.view.video }
    val last = Sound.last
    if (p == null && (last == null || !home)) return
    val open = stringResource(R.string.open_player)
    Surface(color = MaterialTheme.colorScheme.secondaryContainer) {
        Row(Modifier.fillMaxWidth().clickable(onClickLabel = open) { model.showing.openPlayer(play = false) }.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
            .padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(vertical = 4.dp)) {
                Text(p?.name ?: last!!.file.nameWithoutExtension, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val below = if (p == null) stringResource(R.string.go_on_from, time(last!!.position)) else p.artist ?: p.view.top?.name.orEmpty()
                if (below.isNotEmpty()) Text(below, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (p?.playing == true) Tool(Icons.Outlined.Pause, stringResource(R.string.player_pause)) { p.pause() }
            else Tool(Icons.Outlined.PlayArrow, stringResource(R.string.player_play)) { if (p != null) p.play() else model.showing.openPlayer() }
            if (p != null) Tool(Icons.Outlined.SkipNext, stringResource(R.string.player_next)) { Sound.skip(1) }
            Tool(Icons.Outlined.Close, stringResource(R.string.close_player)) { Sound.forget() }
        }
    }
}
