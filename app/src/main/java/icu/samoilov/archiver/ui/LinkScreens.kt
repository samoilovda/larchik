@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package icu.samoilov.archiver.ui

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import icu.samoilov.archiver.ArchiverModel
import icu.samoilov.archiver.LinkView
import icu.samoilov.archiver.Near
import icu.samoilov.archiver.R
import kotlinx.coroutines.delay

@Composable
private fun Hint(text: String, modifier: Modifier = Modifier) = Text(text, modifier, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)

/** Read out sign by sign: as a word it would be nonsense. */
@Composable
private fun Code(code: String) {
    val spoken = stringResource(R.string.link_code, code.toList().joinToString(" "))
    Hint(stringResource(R.string.link_code, code), Modifier.semantics { contentDescription = spoken })
}

private fun icon(peer: Near.Peer) = if (peer.mobile) Icons.Outlined.PhoneAndroid else Icons.Outlined.Computer

@Composable
internal fun LinkScreen(model: ArchiverModel, tool: LinkView, snackbar: @Composable () -> Unit) {
    val link = model.link
    val near = link.near
    var typing by remember { mutableStateOf(false) }
    var naming by remember { mutableStateOf(false) }
    var leaving by remember { mutableStateOf<Near.Known?>(null) }
    val bad = stringResource(R.string.bad_name)
    val ready = near.status == Near.Status.Ready
    Scaffold(
        topBar = {
            Bar(stringResource(if (tool.files.isEmpty()) R.string.link_devices else R.string.link_to), model.tools::back) {
                More {
                    if (ready) {
                        item(R.string.link_scan, Icons.Outlined.Radar) { link.scan() }
                        item(R.string.link_address, Icons.Outlined.Dialpad) { typing = true }
                    }
                    item(R.string.link_name, Icons.Outlined.DriveFileRenameOutline) { naming = true }
                    if (link.folder.isDirectory) item(R.string.link_folder, Icons.Outlined.FolderOpen) { model.tools.show(link.folder) }
                }
            }
        }, snackbarHost = snackbar,
    ) { padding ->
        LazyColumn(Modifier.padding(padding).fillMaxSize()) {
            item {
                Column(Modifier.padding(16.dp, 8.dp), Arrangement.spacedBy(4.dp)) {
                    if (tool.files.isNotEmpty()) Text(tool.files.singleOrNull()?.name ?: pluralStringResource(R.plurals.files, tool.files.size, tool.files.size), style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.MiddleEllipsis)
                    when (near.status) {
                        Near.Status.Ready -> {
                            Text(stringResource(R.string.link_seen_as, link.name))
                            Code(near.code)
                            Hint(stringResource(R.string.link_about))
                        }
                        Near.Status.NoNetwork -> { Text(stringResource(R.string.link_no_network)); Hint(stringResource(R.string.link_no_network_text)) }
                        Near.Status.NoKey -> { Text(stringResource(R.string.link_no_key)); OutlinedButton(link::renew) { Text(stringResource(R.string.link_renew)) } }
                        Near.Status.NoPort -> Text(stringResource(R.string.link_no_port))
                        Near.Status.Failed -> Text(stringResource(R.string.link_failed))
                        else -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                }
            }
            items(near.parcels, { "parcel" + it.id }) { Going(it) { link.cancel(it) } }
            items(near.peers, { it.id }) { peer ->
                ListItem(
                    { Text(peer.name) },
                    if (tool.files.isEmpty()) Modifier else Modifier.clickable(role = Role.Button, onClickLabel = stringResource(R.string.link_send)) { link.send(peer, tool.files) },
                    leadingContent = { Icon(icon(peer), null, tint = MaterialTheme.colorScheme.primary) },
                    supportingContent = {
                        Column {
                            Text(listOf(peer.model, peer.address).filter { it.isNotEmpty() }.joinToString(" · "))
                            if (peer.trust == Near.Trust.Open) Text(stringResource(R.string.link_open), color = MaterialTheme.colorScheme.error)
                            else { Code(peer.code); Text(stringResource(when (peer.trust) { Near.Trust.Paired -> R.string.link_is_paired; Near.Trust.Met -> R.string.link_met; else -> R.string.link_new })) }
                        }
                    },
                    trailingContent = {
                        if (peer.trust == Near.Trust.Paired) More { item(R.string.link_unpair, Icons.Outlined.LinkOff) { leaving = Near.Known(peer.id, peer.name, peer.code) } }
                        else if (peer.larchik) TextButton({ link.pair(peer) }, enabled = near.pairing == null) { Text(stringResource(R.string.link_pair)) }
                    },
                )
            }
            items(near.known.filter { known -> near.peers.none { it.id == known.id } }, { "known" + it.id }) { known ->
                ListItem({ Text(known.name) }, leadingContent = { Icon(Icons.Outlined.Link, null, tint = MaterialTheme.colorScheme.onSurfaceVariant) },
                    supportingContent = { Column { Code(known.code); Text(stringResource(R.string.link_away)) } },
                    trailingContent = { More { item(R.string.link_unpair, Icons.Outlined.LinkOff) { leaving = known } } })
            }
            if (ready) item {
                Row(Modifier.padding(16.dp, 12.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
                    // Turning for as long as the screen is open, it would keep the phone drawing for nothing.
                    val turning by produceState(true) { delay(30_000); value = false }
                    if (turning) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Hint(stringResource(R.string.link_looking))
                }
            }
            item {
                HorizontalDivider()
                Row(Modifier.fillMaxWidth().toggleable(link.always, role = Role.Switch) { link.always(it) }.padding(16.dp, 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).padding(end = 16.dp)) { Text(stringResource(R.string.link_always)); Hint(stringResource(R.string.link_always_text)) }
                    Switch(link.always, null)
                }
            }
        }
    }
    if (naming) NameDialog(R.string.link_name, link.name, { naming = false }) { if (it.isBlank()) bad else { link.name(it); null } }
    if (typing) Typing({ typing = false }, link::find)
    leaving?.let { peer ->
        AlertDialog(
            onDismissRequest = { leaving = null }, title = { Text(stringResource(R.string.link_unpair_sure, peer.name)) }, text = { Text(stringResource(R.string.link_unpair_text)) },
            confirmButton = { TextButton({ leaving = null; link.unpair(peer.id) }) { Text(stringResource(R.string.link_unpair)) } },
            dismissButton = { TextButton({ leaving = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
private fun Typing(close: () -> Unit, find: (String) -> Unit) {
    var text by remember { mutableStateOf("") }
    val go = { if (text.isNotBlank()) { close(); find(text) } }
    AlertDialog(
        onDismissRequest = close, title = { Text(stringResource(R.string.link_address)) },
        text = {
            OutlinedTextField(text, { text = it.take(21) }, Modifier.fillMaxWidth(), singleLine = true, supportingText = { Text(stringResource(R.string.link_address_hint)) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done), keyboardActions = KeyboardActions(onDone = { go() }))
        },
        confirmButton = { TextButton(go, enabled = text.isNotBlank()) { Text(stringResource(R.string.link_find)) } },
        dismissButton = { TextButton(close) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun Going(parcel: Near.Parcel, cancel: () -> Unit) = Row(Modifier.fillMaxWidth().padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
    val context = LocalContext.current
    Column(Modifier.weight(1f).padding(vertical = 6.dp), Arrangement.spacedBy(4.dp)) {
        Text(stringResource(if (!parcel.out) R.string.link_receiving else if (parcel.waits) R.string.link_waiting else R.string.link_sending, parcel.name), style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (parcel.waits || parcel.bytes == 0L) LinearProgressIndicator(Modifier.fillMaxWidth())
        else {
            LinearProgressIndicator({ (parcel.done.toFloat() / parcel.bytes).coerceIn(0f, 1f) }, Modifier.fillMaxWidth())
            Hint(stringResource(R.string.link_of, size(context, parcel.done), size(context, parcel.bytes)))
        }
    }
    Tool(Icons.Outlined.Close, stringResource(R.string.cancel), act = cancel)
}

/** What is on its way, under the lists. The files themselves do not have to wait for it. */
@Composable
internal fun LinkBar(model: ArchiverModel) {
    val parcels = model.link.near.parcels
    if (parcels.isEmpty() || model.tools.open is LinkView) return
    Surface(color = MaterialTheme.colorScheme.secondaryContainer) {
        Column(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))) {
            for (parcel in parcels.take(2)) Going(parcel) { model.link.cancel(parcel) }
        }
    }
}

/** Where the devices are while files are held over the list. Only one holder for the whole window: a drag has one place. */
internal object Dock {
    private val spots = HashMap<String, Rect>()
    var over by mutableStateOf<String?>(null)
    fun put(id: String, at: Rect) { spots[id] = at }
    fun hit(at: Offset) = spots.entries.firstOrNull { at in it.value }?.key
    fun clear() { spots.clear(); over = null }
}

/** The devices come up at the bottom while files are dragged, to drop the files on. */
@Composable
internal fun LinkDock(model: ArchiverModel, modifier: Modifier) {
    val link = model.link
    if (link.held == null) return
    DisposableEffect(Unit) { onDispose { Dock.clear() } }
    Surface(modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.surfaceContainerHigh, shadowElevation = 6.dp) {
        val peers = link.near.peers.sortedBy { it.trust != Near.Trust.Paired }
        if (peers.isEmpty()) { Hint(stringResource(R.string.link_looking), Modifier.padding(16.dp, 20.dp)); return@Surface }
        Row(Modifier.horizontalScroll(rememberScrollState()).padding(12.dp, 10.dp), Arrangement.spacedBy(10.dp)) {
            for (peer in peers) key(peer.id) {
                val over = Dock.over == peer.id
                val shape = RoundedCornerShape(12.dp)
                Surface(
                    Modifier.onGloballyPositioned { Dock.put(peer.id, it.boundsInRoot()) }.border(if (over) 3.dp else 1.dp, if (over) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.outlineVariant, shape),
                    shape, if (over) MaterialTheme.colorScheme.tertiaryContainer else MaterialTheme.colorScheme.surface,
                ) {
                    Row(Modifier.heightIn(min = 64.dp).widthIn(min = 112.dp, max = 220.dp).padding(14.dp, 8.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
                        Icon(icon(peer), null, tint = MaterialTheme.colorScheme.primary)
                        Column {
                            Text(peer.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            if (peer.trust == Near.Trust.New) Hint(stringResource(R.string.link_new))
                            else if (peer.trust == Near.Trust.Open) Text(stringResource(R.string.link_open), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }
    }
}

/** What others ask. It comes up wherever the person is. */
@Composable
internal fun LinkDialogs(model: ArchiverModel) {
    val link = model.link
    link.failed?.let { text ->
        AlertDialog(onDismissRequest = {}, text = { Text(text) }, confirmButton = { TextButton({ link.failed = null }) { Text(stringResource(R.string.ok)) } })
        return
    }
    link.near.pairing?.let { pairing -> key(pairing.peer, pairing.digits) { Pairing(pairing, link::match) }; return }
    link.near.offers.firstOrNull { it.asks }?.let { key(it.id) { Asked(it) { yes -> link.answer(it, yes) } }; return }
    link.plain?.let { (peer, files) ->
        val open = peer.trust == Near.Trust.Open
        AlertDialog(
            onDismissRequest = { link.plain = null }, title = { Text(if (open) stringResource(R.string.link_plain_title) else stringResource(R.string.link_first_title, peer.name)) },
            text = {
                if (open) Text(stringResource(R.string.link_plain_text, peer.name))
                else Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { Text(stringResource(R.string.link_first_text)); Code(peer.code) }
            },
            confirmButton = { TextButton({ link.send(peer, files, sure = true) }) { Text(stringResource(R.string.link_send)) } },
            dismissButton = { TextButton({ link.plain = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

/** What comes by itself may come right under a finger that was about to tap something else. */
@Composable
private fun settled(): Boolean {
    var ready by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { delay(800); ready = true }
    return ready
}

@Composable
private fun Pairing(pairing: Near.Pairing, match: (Boolean) -> Unit) {
    val ready = settled()
    AlertDialog(
        onDismissRequest = {}, title = { Text(stringResource(if (pairing.here) R.string.link_pair_title else R.string.link_pair_asked, pairing.name)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(12.dp)) {
                val spoken = pairing.digits.toList().joinToString(" ")
                Text(pairing.digits.chunked(3).joinToString(" "), Modifier.semantics { contentDescription = spoken }, style = MaterialTheme.typography.displaySmall)
                Text(stringResource(if (pairing.said) R.string.link_pair_wait else R.string.link_pair_text))
                if (!pairing.here && !pairing.said) Text(stringResource(R.string.link_pair_stranger))
            }
        },
        confirmButton = { if (!pairing.said) TextButton({ match(true) }, enabled = ready) { Text(stringResource(R.string.link_match)) } },
        dismissButton = { TextButton({ match(false) }, enabled = ready) { Text(stringResource(if (pairing.said) R.string.cancel else R.string.link_no_match)) } },
    )
}

@Composable
private fun Asked(offer: Near.Offer, answer: (Boolean) -> Unit) {
    val context = LocalContext.current
    val ready = settled()
    AlertDialog(
        onDismissRequest = {}, title = { Text(stringResource(R.string.link_wants, offer.name), Modifier.semantics { liveRegion = LiveRegionMode.Assertive; heading() }) },
        text = {
            LazyColumn(Modifier.heightIn(max = 360.dp)) {
                item {
                    Column(Modifier.padding(bottom = 8.dp), Arrangement.spacedBy(4.dp)) {
                        Text(pluralStringResource(R.plurals.files, offer.count, offer.count) + " · " + size(context, offer.bytes), style = MaterialTheme.typography.titleMedium)
                        if (offer.proved == Near.Proof.None) Hint(stringResource(R.string.link_unproved))
                        else { Code(offer.code); Hint(stringResource(if (offer.proved == Near.Proof.Shown) R.string.link_new else R.string.link_met)) }
                        Hint(stringResource(R.string.link_where))
                    }
                }
                items(offer.files.take(MOST), { it.number }) { Text("${it.name} · ${size(context, it.bytes)}", Modifier.padding(vertical = 2.dp), style = MaterialTheme.typography.bodyMedium) }
                if (offer.files.size > MOST) item { Hint(stringResource(R.string.more, offer.files.size - MOST)) }
            }
        },
        confirmButton = { TextButton({ answer(true) }, enabled = ready) { Text(stringResource(R.string.link_accept)) } },
        dismissButton = { TextButton({ answer(false) }, enabled = ready) { Text(stringResource(R.string.link_decline)) } },
    )
}

private const val MOST = 200
