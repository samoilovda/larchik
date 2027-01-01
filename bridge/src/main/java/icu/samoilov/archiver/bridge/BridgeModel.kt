package icu.samoilov.archiver.bridge

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.text.format.Formatter
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import icu.samoilov.archiver.bridge.net.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.ScheduledThreadPoolExecutor

internal sealed interface Status {
    data object Starting : Status
    data object NoNetwork : Status
    data object NoKey : Status
    data class Ready(val addresses: List<String>) : Status
}

/** One transfer on the screen, in or out. */
internal data class Going(val peer: String, val out: Boolean, val accepted: Boolean, val done: Long, val total: Long, val file: String)

/** All state is changed on the main thread. The network exists only between [start] and [stop], that is, while the screen is seen. */
internal class BridgeModel(app: Application) : AndroidViewModel(app) {
    private val settings = app.getSharedPreferences("bridge", Context.MODE_PRIVATE)
    private val downloads = Downloads(app)
    private var identity: Identity? = null
    private var tidied = false
    @Volatile private var engine: Engine? = null
    @Volatile private var sender: Sender? = null

    var status by mutableStateOf<Status>(Status.Starting); private set
    var alias by mutableStateOf(settings.getString("alias", null) ?: safeText(Build.MODEL).ifEmpty { "Android" }); private set
    var code by mutableStateOf(""); private set
    var peers by mutableStateOf<List<Seen>>(emptyList()); private set
    var files by mutableStateOf<List<SharedFile>>(emptyList()); private set
    var reading by mutableStateOf(false); private set
    var request by mutableStateOf<Offer?>(null); private set
    var going by mutableStateOf<Going?>(null); private set
    /** Files were handed over during a transfer, and their turn comes after it. */
    var queued by mutableStateOf(false); private set
    var message by mutableStateOf<String?>(null)
    var scan by mutableFloatStateOf(-1f); private set
    var fresh = true; private set

    private fun text(id: Int, vararg values: Any) = getApplication<Application>().getString(id, *values)
    private fun count(n: Int) = getApplication<Application>().resources.getQuantityString(R.plurals.files, n, n)

    private inner class Engine(val identity: Identity) : Listener {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        // Ends calls that take too long. Two, so that one slow close does not hold up the others.
        val clock = ScheduledThreadPoolExecutor(2) { Thread(it, "clock").apply { isDaemon = true } }.apply { removeOnCancelPolicy = true }
        val client = Client(identity, clock)
        val receiver: Receiver = Receiver(identity, downloads, this, clock) { me() }
        val discovery = Discovery(client, ::me) { met(it) }

        fun me(): Device = Device(alias, safeText(Build.MANUFACTURER.replaceFirstChar(Char::uppercase), 40), "mobile", identity.fingerprint, receiver.port.takeIf { it != 0 } ?: PORT)

        /** Runs on the main thread, and not at all once the screen is gone. */
        fun here(act: () -> Unit) { viewModelScope.launch { if (engine === this@Engine) act() } }

        override fun met(peer: Peer) = met(peer, false)
        fun met(peer: Peer, stays: Boolean) = here { peers = peers.with(Seen(peer, SystemClock.elapsedRealtime(), stays)) }
        override fun asked(offer: Offer) = here { message = null; request = offer }
        override fun withdrawn(offer: Offer) = here { if (request === offer) request = null; message = text(R.string.withdrawn, offer.from.device.alias) }
        override fun noRoom(offer: Offer) = here { message = text(R.string.no_room, offer.from.device.alias, size(offer.size)) }
        override fun started(offer: Offer) = here {
            request = null
            going = Going(offer.from.device.alias, out = false, accepted = true, 0, offer.size, offer.files[0].name)
            viewModelScope.launch { while (engine === this@Engine && going?.out == false) { going = going?.copy(done = receiver.received, file = receiver.current ?: going!!.file); delay(200) } }
        }
        override fun ended(offer: Offer, saved: Int, how: End) = here {
            going = null; queued = false
            if (how == End.Done) offer.proved?.let(::remember)
            message = when (how) {
                End.Done -> text(R.string.received, count(saved))
                End.Broken -> text(R.string.received_part, saved, offer.files.size)
                End.ByUs, End.ByThem -> text(R.string.received_cancelled, saved, offer.files.size)
            }
        }
        override fun cancelled(by: InetAddress, id: String?) { sender?.cancelled(by, id) }

        fun run() = scope.launch {
            while (isActive) {
                val networks = networks()
                receiver.listen(networks.map { it.address })
                val addresses = if (receiver.port == 0) emptyList() else networks.map { it.address.hostAddress + if (receiver.port == PORT) "" else ":${receiver.port}" }
                here {
                    status = if (addresses.isEmpty()) Status.NoNetwork else Status.Ready(addresses)
                    // Devices answer every announcement, so one that was silent for a while has left.
                    peers = peers.filter { it.stays || SystemClock.elapsedRealtime() - it.at <= 20_000 }
                }
                if (addresses.isNotEmpty()) discovery.announce(networks)
                delay(4000)
            }
        }

        fun close() { scope.cancel(); receiver.close(); discovery.close(); clock.schedule({ clock.shutdownNow() }, 10, java.util.concurrent.TimeUnit.SECONDS) }
    }

    private fun size(bytes: Long): String = Formatter.formatFileSize(getApplication(), bytes)

    fun start() {
        if (visible) return
        visible = true
        // Android starts a new window before it stops the one that was closed.
        shown?.takeIf { it !== this }?.stop()
        shown = this
        viewModelScope.launch {
            val id = identity ?: withContext(Dispatchers.IO) { try { if (!tidied) downloads.tidy(); Keys.identity() } catch (_: Exception) { null } }
            tidied = true
            // The one before may still hold the port.
            closing?.join()
            if (!visible || engine != null) return@launch
            if (id == null) { status = Status.NoKey; return@launch }
            identity = id
            code = shortCode(id.fingerprint)
            engine = Engine(id).also { it.run() }
        }
    }
    private var visible = false

    private companion object {
        /** Outlives the window: closed with Back and opened again at once, the app is the same process with a new model. */
        val closers = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        var closing: Job? = null
        var shown: BridgeModel? = null
    }

    fun stop() {
        visible = false
        if (shown === this) shown = null
        val engine = engine ?: return
        this.engine = null
        if (going != null || request != null) message = text(R.string.left)
        sender?.cancel(); sender = null
        going = null; queued = false; request = null; scan = -1f
        peers = emptyList()
        status = Status.Starting
        // Not on this thread: closing waits for locks that a transfer may hold.
        closing = closers.launch { engine.close() }
    }

    override fun onCleared() = stop()

    fun rename(name: String) { alias = safeText(name).ifEmpty { return }; settings.edit { putString("alias", alias) } }

    fun knows(print: String?) = print != null && print in settings.getStringSet("known", null).orEmpty()
    private fun remember(print: String) {
        if (print.isEmpty() || knows(print)) return
        settings.edit { putStringSet("known", settings.getStringSet("known", null).orEmpty().toList().takeLast(199).toSet() + print) }
    }

    /** Files from another app. */
    fun take(intent: Intent) {
        fresh = false
        if (intent.action !in setOf(Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE, "icu.samoilov.archiver.addon.FILES")) return
        val uris = SharedFile.uris(getApplication(), intent)
        if (uris.isEmpty()) { message = text(R.string.nothing); return }
        if (uris.size > SharedFile.MOST) { message = text(R.string.too_many, SharedFile.MOST); return }
        message = null
        queued = going != null
        reading = true
        files = emptyList()
        taking?.cancel()
        taking = viewModelScope.launch {
            val read = runInterruptible(Dispatchers.IO) { uris.mapNotNull { SharedFile.read(getApplication(), it) } }
            files = read
            reading = false
            if (read.isEmpty()) { queued = false; message = text(R.string.nothing) } else if (read.size < uris.size) message = text(R.string.skipped, uris.size - read.size)
        }
    }
    private var taking: Job? = null

    fun drop() { taking?.cancel(); reading = false; files = emptyList(); message = null }

    fun answer(yes: Boolean) {
        val offer = request ?: return
        request = null
        engine?.run { scope.launch { receiver.decide(offer, yes) } }
    }

    fun send(peer: Peer) {
        val engine = engine ?: return
        if (sender != null || going != null || files.isEmpty()) return
        val sent = files
        val sending = Sender(engine.client, engine.me(), peer, sent)
        sender = sending
        message = null
        val name = peer.device.alias
        going = Going(name, out = true, accepted = false, 0, sending.total, sent[0].name)
        viewModelScope.launch {
            val job = launch { while (true) { delay(200); going = going?.copy(accepted = sending.accepted, done = sending.sent, total = sending.total, file = sent[sending.current].name) } }
            // Null when a request came in first and is about to be shown instead.
            val outcome = withContext(Dispatchers.IO) { if (!engine.receiver.claim()) null else try { sending.send() } finally { engine.receiver.release() } }
            job.cancel()
            // The screen was closed, which has been said already.
            if (sender !== sending) return@launch
            sender = null
            going = null; queued = false
            if (outcome is Outcome.Sent && outcome.count > 0 && peer.device.secure) remember(peer.device.fingerprint)
            if (outcome != null) message = when (outcome) {
                is Outcome.Sent -> if (outcome.count == outcome.total) text(R.string.sent, name, count(outcome.count)) else text(R.string.sent_some, name, outcome.count, outcome.total)
                is Outcome.Broken -> text(R.string.sent_part, name, outcome.count, outcome.total)
                Outcome.Refused -> text(R.string.refused, name)
                Outcome.Busy -> text(R.string.busy, name)
                Outcome.Locked -> text(R.string.locked, name)
                Outcome.Unreachable -> text(R.string.unreachable, name)
                is Outcome.Stranger -> if (outcome.count == 0) text(R.string.stranger, name) else text(R.string.stranger_later, name, outcome.count, outcome.total)
                Outcome.Nothing -> text(R.string.took_none, name)
                Outcome.Failed -> text(R.string.failed, name)
                Outcome.TooOften -> text(R.string.too_often, name)
                Outcome.Cancelled -> text(R.string.stopped)
            }
        }
    }

    fun cancel() {
        sender?.let { it.cancel(); return }
        val engine = engine ?: return
        engine.scope.launch {
            val (peer, id) = engine.receiver.cancel() ?: return@launch
            try { engine.client.post(peer, "/cancel?sessionId=" + encode(id), null, wait = 2000, connect = 2000, within = 3000) } catch (_: IOException) {}
        }
    }

    fun search() {
        val engine = engine ?: return
        if (scan >= 0) return
        scan = 0f
        val before = peers.size
        // In the scope of the engine, so that leaving the screen ends it.
        engine.scope.launch {
            runInterruptible { scan(engine.client, engine.me(), neighbours(networks()), PORT, { engine.met(it, true) }) { part -> engine.here { if (scan >= 0) scan = part } } }
            engine.here { scan = -1f; if (peers.size <= before) message = text(R.string.scan_none) }
        }
    }

    /** Null when found, otherwise what to say. */
    suspend fun find(typed: String): Int? {
        val (address, port) = typedAddress(typed) ?: return R.string.address_wrong
        val engine = engine ?: return R.string.address_nobody
        val peer = withContext(Dispatchers.IO) { try { lookAt(engine.client, engine.me(), address, port, 3000) } catch (_: IOException) { null } } ?: return R.string.address_nobody
        if (peer.device.fingerprint == engine.identity.fingerprint) return R.string.address_nobody
        // The screen may have been left meanwhile.
        if (this.engine === engine) peers = peers.with(Seen(peer, SystemClock.elapsedRealtime(), stays = true), first = true)
        return null
    }
}
