@file:OptIn(ExperimentalMaterial3Api::class)

package icu.samoilov.archiver.bridge

import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.InsertDriveFile
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import icu.samoilov.archiver.bridge.net.Offer
import icu.samoilov.archiver.bridge.net.Peer
import icu.samoilov.archiver.bridge.net.key
import icu.samoilov.archiver.bridge.net.safeText
import icu.samoilov.archiver.bridge.net.shortCode
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
private fun size(bytes: Long): String = Formatter.formatFileSize(LocalContext.current, bytes)

@Composable
private fun count(n: Int) = pluralStringResource(R.plurals.files, n, n)

@Composable
private fun Quiet(text: String, modifier: Modifier = Modifier) = Text(text, modifier, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)

@Composable
private fun Heading(text: String, modifier: Modifier = Modifier) = Text(text, modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)

/** The same frame for every state. On a tablet the lines stay short enough to read. */
@Composable
private fun Frame(title: String, back: (() -> Unit)?, buttons: (@Composable () -> Unit)? = null, content: LazyListScope.() -> Unit) = Scaffold(
    topBar = { TopAppBar({ Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.semantics { heading() }) }, navigationIcon = { if (back != null) IconButton(back) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, stringResource(R.string.back)) } }) },
    bottomBar = { if (buttons != null) Box(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background).windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)).padding(16.dp, 8.dp), Alignment.Center) { Box(Modifier.widthIn(max = 640.dp)) { buttons() } } },
    contentWindowInsets = WindowInsets.safeDrawing,
) { padding ->
    Box(Modifier.fillMaxSize(), Alignment.TopCenter) {
        LazyColumn(Modifier.widthIn(max = 640.dp).fillMaxSize(), contentPadding = PaddingValues(16.dp, padding.calculateTopPadding() + 8.dp, 16.dp, padding.calculateBottomPadding() + 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
    }
}

/** Two buttons side by side, or one under the other when the text is large. */
@Composable
private fun Pair(first: @Composable (Modifier) -> Unit, second: @Composable (Modifier) -> Unit) =
    if (LocalConfiguration.current.fontScale >= 1.3f) Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { second(Modifier.fillMaxWidth()); first(Modifier.fillMaxWidth()) }
    else Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) { first(Modifier.weight(1f)); second(Modifier.weight(1f)) }

@Composable
private fun Panel(content: @Composable ColumnScope.() -> Unit) = Surface(Modifier.fillMaxWidth(), RoundedCornerShape(16.dp), MaterialTheme.colorScheme.surfaceContainer) { Column(Modifier.padding(16.dp), Arrangement.spacedBy(6.dp), content = content) }

private fun LazyListScope.message(model: BridgeModel) {
    val text = model.message ?: return
    item("message") {
        Surface(Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }, RoundedCornerShape(16.dp), MaterialTheme.colorScheme.tertiaryContainer) {
            Row(Modifier.padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(text, Modifier.weight(1f).padding(vertical = 12.dp))
                IconButton({ model.message = null }) { Icon(Icons.Outlined.Close, stringResource(R.string.close)) }
            }
        }
    }
}

@Composable
internal fun BridgeScreen(model: BridgeModel, leave: () -> Unit) {
    val request = model.request
    val going = model.going
    when {
        request != null -> Request(model, request)
        going != null -> Progress(model, going)
        model.files.isNotEmpty() || model.reading -> Send(model, leave)
        else -> Home(model)
    }
}

@Composable
private fun Home(model: BridgeModel) {
    var renaming by remember { mutableStateOf<String?>(null) }
    Frame(stringResource(R.string.app_name), null) {
        message(model)
        item("status") {
            Panel {
                val status = model.status
                Heading(stringResource(when (status) { Status.Starting -> R.string.starting; Status.NoNetwork -> R.string.no_network; is Status.Ready -> R.string.ready; Status.NoKey -> R.string.app_name }), Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                when (status) {
                    Status.NoNetwork -> Quiet(stringResource(R.string.no_network_text))
                    Status.NoKey -> Quiet(stringResource(R.string.no_key))
                    is Status.Ready -> {
                        Quiet(stringResource(R.string.ready_text))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) { Quiet(stringResource(R.string.your_name)); Text(model.alias, style = MaterialTheme.typography.titleMedium) }
                            IconButton({ renaming = model.alias }) { Icon(Icons.Outlined.Edit, stringResource(R.string.rename)) }
                        }
                        Text(stringResource(R.string.address, status.addresses.joinToString()))
                        Code(model.code)
                        Quiet(stringResource(R.string.code_text))
                    }
                    Status.Starting -> {}
                }
            }
        }
        item("how") { Quiet(stringResource(R.string.how_to_send)) }
    }
    renaming?.let { name ->
        val done = { model.rename(name); renaming = null }
        AlertDialog(
            onDismissRequest = { renaming = null }, title = { Text(stringResource(R.string.your_name)) },
            text = { OutlinedTextField(name, { renaming = it.take(60) }, Modifier.fillMaxWidth(), singleLine = true, label = { Text(stringResource(R.string.your_name)) }, keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done), keyboardActions = KeyboardActions(onDone = { if (name.isNotBlank()) done() })) },
            confirmButton = { TextButton(done, enabled = name.isNotBlank()) { Text(stringResource(R.string.save)) } },
            dismissButton = { TextButton({ renaming = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

/** Read out sign by sign: as a word it would be nonsense. */
@Composable
private fun Code(code: String) {
    val spoken = stringResource(R.string.code, code.toList().joinToString(" "))
    Text(stringResource(R.string.code, code), Modifier.semantics { contentDescription = spoken })
}

@Composable
private fun Send(model: BridgeModel, leave: () -> Unit) {
    BackHandler(onBack = leave)
    var typing by remember { mutableStateOf(false) }
    var plain by remember { mutableStateOf<Peer?>(null) }
    Frame(stringResource(R.string.send_to), leave) {
        message(model)
        item("files") {
            Panel {
                if (model.reading) { Text(stringResource(R.string.reading)); LinearProgressIndicator(Modifier.fillMaxWidth()) } else {
                    Text(count(model.files.size) + " · " + size(model.files.sumOf { it.size }), style = MaterialTheme.typography.titleMedium)
                    for (file in model.files.take(3)) Quiet(safeText(file.name, 120))
                    if (model.files.size > 3) Quiet(stringResource(R.string.more, model.files.size - 3))
                }
            }
        }
        if (model.status == Status.NoNetwork) item("none") { Panel { Heading(stringResource(R.string.no_network)); Quiet(stringResource(R.string.no_network_text)) } }
        else if (model.status == Status.NoKey) item("none") { Quiet(stringResource(R.string.no_key)) }
        else {
            items(model.peers, { it.peer.key }) { seen ->
                PeerCard(model, seen.peer, !model.reading) { if (seen.peer.device.secure) model.send(seen.peer) else plain = seen.peer }
            }
            item("looking") { Row(verticalAlignment = Alignment.CenterVertically) { CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp); Spacer(Modifier.width(12.dp)); Quiet(stringResource(R.string.looking)) } }
            item("more") {
                Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(4.dp)) {
                    if (model.scan >= 0) { Quiet(stringResource(R.string.scanning)); LinearProgressIndicator({ model.scan }, Modifier.fillMaxWidth()) }
                    else Wide(Icons.Outlined.Radar, R.string.scan, model.status is Status.Ready) { model.search() }
                    Wide(Icons.Outlined.Dialpad, R.string.by_address, model.status is Status.Ready) { typing = true }
                }
            }
        }
    }
    if (typing) Typing(model) { typing = false }
    plain?.let { peer ->
        AlertDialog(
            onDismissRequest = { plain = null }, title = { Text(stringResource(R.string.plain_title)) }, text = { Text(stringResource(R.string.plain_text, peer.device.alias)) },
            confirmButton = { TextButton({ plain = null; model.send(peer) }) { Text(stringResource(R.string.send)) } },
            dismissButton = { TextButton({ plain = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
private fun Wide(icon: ImageVector, text: Int, on: Boolean, act: () -> Unit) = TextButton(act, Modifier.heightIn(min = 48.dp), enabled = on) { Icon(icon, null); Spacer(Modifier.width(8.dp)); Text(stringResource(text)) }

@Composable
private fun PeerCard(model: BridgeModel, peer: Peer, on: Boolean, send: () -> Unit) = Surface(send, Modifier.fillMaxWidth(), on, RoundedCornerShape(16.dp), MaterialTheme.colorScheme.surfaceContainer) {
    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(if (peer.device.type == "mobile") Icons.Outlined.PhoneAndroid else Icons.Outlined.Computer, null, tint = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(peer.device.alias, style = MaterialTheme.typography.titleMedium)
            Quiet(listOfNotNull(peer.device.model, peer.address.hostAddress).joinToString(" · "))
            if (!peer.device.secure) Text(stringResource(R.string.plain), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
            else {
                if (peer.device.fingerprint.isNotEmpty()) Code(shortCode(peer.device.fingerprint))
                Quiet(stringResource(if (model.knows(peer.device.fingerprint)) R.string.known else R.string.unknown))
            }
        }
    }
}

@Composable
private fun Typing(model: BridgeModel, close: () -> Unit) {
    var text by remember { mutableStateOf("") }
    var wrong by remember { mutableStateOf<Int?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val find = { if (!busy && text.isNotBlank()) { busy = true; scope.launch { wrong = model.find(text); busy = false; if (wrong == null) close() } } }
    AlertDialog(
        onDismissRequest = close, title = { Text(stringResource(R.string.by_address)) },
        text = { OutlinedTextField(text, { text = it.take(21); wrong = null }, Modifier.fillMaxWidth(), singleLine = true, isError = wrong != null, label = { Text(stringResource(R.string.by_address)) },
            supportingText = { Text(stringResource(wrong ?: R.string.address_hint)) }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done), keyboardActions = KeyboardActions(onDone = { find() })) },
        confirmButton = { TextButton({ find() }, enabled = !busy && text.isNotBlank()) { Text(stringResource(R.string.find)) } },
        dismissButton = { TextButton(close) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun Request(model: BridgeModel, offer: Offer) {
    BackHandler { model.answer(false) }
    // The request comes by itself, maybe right under a finger that was about to tap something else.
    var ready by remember(offer) { mutableStateOf(false) }
    LaunchedEffect(offer) { delay(800); ready = true }
    val device = offer.from.device
    Frame(stringResource(R.string.app_name), null, {
        Pair({ OutlinedButton({ model.answer(false) }, it, enabled = ready) { Text(stringResource(R.string.decline)) } }, { Button({ model.answer(true) }, it, enabled = ready) { Text(stringResource(R.string.accept)) } })
    }) {
        item { Heading(stringResource(R.string.wants, device.alias), Modifier.semantics { liveRegion = LiveRegionMode.Assertive }) }
        item { Text(count(offer.files.size) + " · " + size(offer.size), style = MaterialTheme.typography.titleMedium) }
        item {
            Panel {
                Quiet(listOfNotNull(device.model, offer.from.address.hostAddress).joinToString(" · "))
                if (offer.proved == null) Quiet(stringResource(R.string.unproved)) else {
                    Code(shortCode(offer.proved))
                    Quiet(stringResource(if (model.knows(offer.proved)) R.string.known else R.string.unknown))
                }
            }
        }
        items(offer.files) { file ->
            Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}, verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.AutoMirrored.Outlined.InsertDriveFile, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Column(Modifier.padding(start = 12.dp)) { Text(file.name); Quiet(size(file.size)) }
            }
        }
        item { Quiet(stringResource(R.string.saved_where)) }
    }
}

@Composable
private fun Progress(model: BridgeModel, going: Going) {
    val context = LocalContext.current
    // Going back would close the window and with it the connection. That takes the button.
    BackHandler { android.widget.Toast.makeText(context, R.string.finish_first, android.widget.Toast.LENGTH_SHORT).show() }
    Frame(stringResource(R.string.app_name), null, { OutlinedButton(model::cancel, Modifier.fillMaxWidth()) { Text(stringResource(R.string.cancel)) } }) {
        message(model)
        item { Heading(stringResource(if (!going.out) R.string.receiving else if (going.accepted) R.string.sending else R.string.waiting, going.peer), Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
        item {
            Panel {
                if (!going.accepted) LinearProgressIndicator(Modifier.fillMaxWidth()) else {
                    Text(safeText(going.file, 120))
                    LinearProgressIndicator({ if (going.total == 0L) 0f else (going.done.toFloat() / going.total).coerceIn(0f, 1f) }, Modifier.fillMaxWidth())
                    Quiet(stringResource(R.string.of, size(going.done), size(going.total)))
                }
            }
        }
        if (model.queued) item { Quiet(stringResource(R.string.queued)) }
        item { Quiet(stringResource(R.string.keep_open)) }
    }
}
