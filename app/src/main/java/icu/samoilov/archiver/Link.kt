package icu.samoilov.archiver

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.os.SystemClock
import android.provider.Settings
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.viewModelScope
import icu.samoilov.archiver.engine.RustCore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/** What the program that sends files between devices has said so far. Its lines are in docs/link.md. */
internal data class Near(
    val status: Status = Status.Off, val code: String = "", val peers: List<Peer> = emptyList(), val offers: List<Offer> = emptyList(),
    val parcels: List<Parcel> = emptyList(), val pairing: Pairing? = null, val known: List<Known> = emptyList(),
) {
    enum class Status { Off, Starting, Ready, NoNetwork, NoPort, NoKey, Failed }
    enum class Trust { New, Met, Paired, Open }
    data class Peer(val id: String, val name: String, val mobile: Boolean, val model: String, val address: String, val code: String, val trust: Trust, val larchik: Boolean)
    /** @property proved how the sender has shown who it is */
    data class Offer(val id: String, val peer: String, val name: String, val code: String, val proved: Proof, val count: Int, val bytes: Long, val files: List<Entry> = emptyList(), val asks: Boolean = false)
    /** A paired device, here or not. */
    data class Known(val id: String, val name: String, val code: String)
    enum class Proof { Paired, Met, Shown, None }
    data class Entry(val number: Int, val bytes: Long, val name: String)
    /** @property name of the other device: it may be gone from the list before the parcel ends */
    data class Parcel(val id: String, val out: Boolean, val peer: String, val name: String, val count: Int, val bytes: Long, val done: Long = 0, val waits: Boolean = false)
    /**
     * @property here it was begun on this phone, and not by the other one
     * @property said this side has answered, and waits for the other
     */
    data class Pairing(val peer: String, val name: String, val digits: String, val here: Boolean = false, val said: Boolean = false)

    /** What is worth telling once. */
    sealed interface News {
        data class Kept(val path: String) : News
        data class End(val parcel: Parcel, val result: String, val done: Int, val count: Int, val text: String = "") : News
        data class Paired(val name: String) : News
        data class Unmatched(val name: String, val reason: String) : News
        /** Some of a folder stayed behind: links, and what could not be read. */
        data class Skipped(val count: Int) : News
        /** A search of the whole network is over. */
        data class Scanned(val found: Int) : News
        data class Trouble(val what: String, val text: String) : News
    }

    private fun name(peer: String) = peers.find { it.id == peer }?.name ?: offers.find { it.peer == peer }?.name ?: "?"

    /** @return the state after one line. A line that makes no sense changes nothing: the program may be newer. */
    fun take(line: String): kotlin.Pair<Near, News?> {
        val f = line.split('\t').map(RustCore::unescape)
        return try { take(f) } catch (_: IndexOutOfBoundsException) { this to null } catch (_: NumberFormatException) { this to null }
    }

    private fun take(f: List<String>): kotlin.Pair<Near, News?> = when (f[0]) {
        "ready" -> copy(status = Status.Ready, code = f[1]) to null
        "off" -> copy(status = when (f[1]) { "key" -> Status.NoKey; "port" -> Status.NoPort; else -> Status.NoNetwork }, peers = emptyList()) to null
        "peer" -> {
            val peer = Peer(f[1], f[2], f[3] == "mobile", f[4], f[5], f[6], when (f[7]) { "paired" -> Trust.Paired; "met" -> Trust.Met; "open" -> Trust.Open; else -> Trust.New }, f.getOrNull(8) == "larchik")
            // In its old place, so that nothing moves under a finger.
            (if (peers.any { it.id == peer.id }) copy(peers = peers.map { if (it.id == peer.id) peer else it }) else copy(peers = peers + peer)) to null
        }
        "knows" -> copy(known = known.filter { it.id != f[1] } + Known(f[1], f[2], f[3])) to null
        "unpaired" -> copy(known = known.filter { it.id != f[1] }) to null
        "skipped" -> this to News.Skipped(f[2].toInt())
        "gone" -> copy(peers = peers.filter { it.id != f[1] }) to null
        "offer" -> copy(offers = offers + Offer(f[1], f[2], f[3], f[4], when (f[5]) { "paired" -> Proof.Paired; "met" -> Proof.Met; "shown" -> Proof.Shown; else -> Proof.None }, f[6].toInt(), f[7].toLong(), ArrayList())) to null
        // There may be thousands. Until all are here nobody looks at the list, so it grows in place.
        "file" -> { (offers.find { it.id == f[1] && !it.asks }?.files as? ArrayList)?.add(Entry(f[2].toInt(), f[3].toLong(), f[4])); this to null }
        "asks" -> copy(offers = offers.map { if (it.id == f[1]) it.copy(files = it.files.toList(), asks = true) else it }) to null
        "withdrawn" -> copy(offers = offers.filter { it.id != f[1] }) to null
        "began" -> Parcel(f[1], f[2] == "out", f[3], offers.find { it.id == f[1] }?.name ?: name(f[3]), f[4].toInt(), f[5].toLong()).let { copy(parcels = parcels.filter { p -> p.id != it.id } + it, offers = offers.filter { o -> o.id != it.id }) to null }
        "waits" -> parcel(f[1]) { it.copy(waits = true) } to null
        "at" -> parcel(f[1]) { it.copy(waits = false, done = f[2].toLong()) } to null
        "kept" -> this to News.Kept(f[2])
        "end" -> {
            // An offer there is no room for ends before it is asked about.
            val parcel = parcels.find { it.id == f[1] } ?: offers.find { it.id == f[1] }?.let { Parcel(it.id, false, it.peer, it.name, it.count, it.bytes) }
            copy(parcels = parcels.filter { it.id != f[1] }, offers = offers.filter { it.id != f[1] }) to parcel?.let { News.End(it, f[2], f[3].toInt(), f[4].toInt(), f.getOrElse(5) { "" }) }
        }
        "code" -> copy(pairing = Pairing(f[1], name(f[1]), f[2], f.getOrNull(3) == "here")) to null
        "paired" -> copy(pairing = pairing?.takeIf { it.peer != f[1] }, known = known.filter { it.id != f[1] } + Known(f[1], name(f[1]), peers.find { it.id == f[1] }?.code.orEmpty())) to News.Paired(name(f[1]))
        "unmatched" -> copy(pairing = pairing?.takeIf { it.peer != f[1] }) to News.Unmatched(name(f[1]), f.getOrElse(2) { "" })
        "scanned" -> this to News.Scanned(f[1].toInt())
        "trouble" -> this to News.Trouble(f[1], f.getOrElse(2) { "" })
        else -> this to null
    }

    private fun parcel(id: String, change: (Parcel) -> Parcel) = copy(parcels = parcels.map { if (it.id == id) change(it) else it })
}

/**
 * What the addon may ask for: files a person has sent, and no others, whatever it says. Each only a few times, which is enough for an
 * honest one, and only until its parcel has ended: what is written into the file later is nobody's business there.
 */
internal class Sent(private val now: () -> Long = { SystemClock.elapsedRealtime() }) {
    private class Batch(val left: HashMap<String, Int>, val until: Long) { var parcel: String? = null }
    private val batches = mutableListOf<Batch>()

    fun add(paths: List<String>) { batches += Batch(paths.associateWithTo(HashMap()) { TIMES }, now() + LIMIT) }
    /** Parcels begin in the order they were sent. */
    fun began(parcel: String) { batches.find { it.parcel == null }?.parcel = parcel }
    fun ended(parcel: String) { batches.removeAll { it.parcel == parcel } }
    fun clear() = batches.clear()
    fun hand(path: String): Boolean {
        batches.removeAll { it.until < now() }
        val batch = batches.find { (it.left[path] ?: 0) > 0 } ?: return false
        batch.left.computeIfPresent(path) { _, left -> left - 1 }
        return true
    }
    private companion object { const val TIMES = 3; const val LIMIT = 6 * 3600_000L }
}

/** @return an ordinary file, and never what a link leads to */
private fun opened(path: String): ParcelFileDescriptor? = try {
    val raw = Os.open(path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK or OsConstants.O_CLOEXEC, 0)
    try { if (OsConstants.S_ISREG(Os.fstat(raw).st_mode)) ParcelFileDescriptor.dup(raw) else null } finally { Os.close(raw) }
} catch (_: ErrnoException) { null } catch (_: IOException) { null }

internal class Outgoing(val file: File, val name: String, val size: Long, val time: Long)

/** @return the files in the folders too, and how many things were left out: links, and folders that could not be read */
internal fun outgoing(files: List<File>): kotlin.Pair<List<Outgoing>, Int> {
    val all = mutableListOf<Outgoing>()
    var left = 0
    fun add(file: File, name: String) {
        val about = try { Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS) } catch (_: IOException) { left++; return }
        when {
            about.isRegularFile -> all += Outgoing(file, name, about.size(), about.lastModifiedTime().toMillis() / 1000)
            about.isDirectory -> file.listFiles()?.sortedBy { it.name }?.forEach { if (!it.name.startsWith(".larchik-")) add(it, "$name/${it.name}") } ?: left++
            else -> left++
        }
    }
    for (file in files) add(file, file.name)
    return all to left
}

/** The devices near by. @property files what to send to the one that is tapped, empty to only look and receive */
internal class LinkView(val files: List<File>) : Tools.Tool()

/**
 * Sends files to other devices in the local network and takes theirs. Larchik itself has no way to the network: that is the business
 * of the addon "Bridge", a service that is bound only while somebody needs it. It sees no file but those that were sent, see docs/link.md.
 */
internal class Link(private val app: Application, private val model: ArchiverModel) {
    var near by mutableStateOf(Near()); private set
    /** Files in the hand, held over the devices at the bottom. */
    var held by mutableStateOf<Transfer?>(null)
    /** A pairing that failed. It has to be read before the next one may ask: otherwise other digits could slip under the finger. */
    var failed by mutableStateOf<String?>(null)
    /** A device without encryption, or a stranger files were dropped on, is asked about first. */
    var plain by mutableStateOf<kotlin.Pair<Near.Peer, List<File>>?>(null)
    val folder: File get() = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).resolve("Larchik")

    private val settings get() = model.settings
    /** Others see this phone while Larchik is open, not only on the screen with the devices. */
    var always by mutableStateOf(settings.getBoolean("linkAlways", false)); private set
    fun always(on: Boolean) { always = on; settings.edit().putBoolean("linkAlways", on).apply(); settle() }
    var name by mutableStateOf(settings.getString("linkName", null) ?: Settings.Global.getString(app.contentResolver, Settings.Global.DEVICE_NAME)?.ifBlank { null } ?: Build.MODEL); private set
    fun name(text: String) {
        name = text.trim().take(60).ifEmpty { return }
        settings.edit().putString("linkName", name).apply()
        say("name", name)
    }

    /** The addon is here. Without it nothing of this is offered. */
    var there by mutableStateOf(settings.getBoolean("linkThere", false)); private set
    /** One talk with the program in the addon, from binding to its service to letting it go. */
    private inner class Talk : ServiceConnection {
        private val writer = Executors.newSingleThreadExecutor()
        @Volatile private var service: IBinder? = null
        private var lines: OutputStream? = null
        /** Said before the service was there. */
        private val waiting = mutableListOf<ByteArray>()
        var over = false; private set

        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            if (over) return
            service = binder
            writer.execute {
                val ends = try { start(binder) } catch (_: RemoteException) { null } catch (_: SecurityException) { null }
                if (ends == null) { model.viewModelScope.launch { ended(this@Talk) }; return@execute }
                lines = ParcelFileDescriptor.AutoCloseOutputStream(ends[0]).also { out -> try { waiting.forEach(out::write); out.flush() } catch (_: IOException) {} }
                waiting.clear()
                thread(name = "link") {
                    try { ParcelFileDescriptor.AutoCloseInputStream(ends[1]).bufferedReader().forEachLine { line -> model.viewModelScope.launch { if (talk === this@Talk) take(line) } } } catch (_: IOException) {}
                    model.viewModelScope.launch { ended(this@Talk) }
                }
            }
        }
        override fun onServiceDisconnected(name: ComponentName) = ended(this)
        override fun onBindingDied(name: ComponentName) = ended(this)
        override fun onNullBinding(name: ComponentName) = ended(this)

        private fun start(binder: IBinder): List<ParcelFileDescriptor>? = call(binder, START, { it.writeInt(if (forget) 1 else 0) }) { reply ->
            if (reply.readInt() == 0) null else List(2) { ParcelFileDescriptor.CREATOR.createFromParcel(reply) }
        }?.also { forget = false }

        private fun <T> call(binder: IBinder, code: Int, write: (android.os.Parcel) -> Unit, read: (android.os.Parcel) -> T): T {
            val data = android.os.Parcel.obtain(); val reply = android.os.Parcel.obtain()
            try { write(data); binder.transact(code, data, reply, 0); reply.readException(); return read(reply) } finally { data.recycle(); reply.recycle() }
        }

        fun say(line: ByteArray) { if (!over) writer.execute { try { lines?.run { write(line); flush() } ?: waiting.add(line) } catch (_: IOException) {} } }

        /** The addon cannot open files itself. @param path null when it is not to be had */
        fun give(token: String, path: String?) { if (!over) writer.execute {
            val file = path?.let(::opened)
            val number = try { file?.let { one -> call(service ?: return@execute, GIVE, { one.writeToParcel(it, 0) }) { it.readInt() } } } catch (_: RemoteException) { null } catch (_: SecurityException) { null } finally { file?.close() }
            try { lines?.run { write((listOfNotNull("given", RustCore.escape(token), number?.takeIf { it >= 0 }).joinToString("\t") + "\n").toByteArray()); flush() } } catch (_: IOException) {}
        } }

        /** With its input gone the program puts its things in order and ends. */
        fun end() {
            if (over) return
            over = true
            writer.execute { try { lines?.close() } catch (_: IOException) {}; try { app.unbindService(this) } catch (_: IllegalArgumentException) {} }
            writer.shutdown()
        }
    }

    private var talk: Talk? = null
    private var forget = false
    private var watch: Job? = null
    private var visible = false
    private var leaving: Job? = null
    /** How often it has ended by itself since it was last wanted: what falls at once is not started for ever. */
    private var falls = 0
    /** The person has asked for the search, and wants to know how it ended. */
    private var asked = false
    private var skipped = 0
    private val sent = Sent()
    val busy get() = near.parcels.isNotEmpty()

    /** Called whenever something changes that the program is needed for. */
    fun settle() {
        val needed = there && (busy || near.pairing != null || visible && (always || model.tools.open is LinkView))
        if (!needed) falls = 0
        if (needed) { leaving?.cancel(); leaving = null; if (talk == null && falls < 3) start() }
        // A look into another app and back, or the screen turned, is no reason to vanish from the others' lists.
        else if (talk != null && leaving == null) leaving = model.viewModelScope.launch { delay(if (visible) 1000 else 20_000); leaving = null; stop() }
        WorkService.also(app, if (busy) app.getString(R.string.link_work) else null)
    }

    fun visible(on: Boolean) {
        visible = on
        settle()
        if (on) model.viewModelScope.launch { 
            val now = withContext(Dispatchers.IO) { Addons.bridge(app) != null }
            // Remembered, so that the button does not come up late at every start.
            if (now != there) { there = now; settings.edit().putBoolean("linkThere", now).apply() }
            shortcut()
            settle()
        }
    }

    /** The one on the icon of Larchik that depends on the addon. */
    private fun shortcut() {
        val (id, label, icon) = if (there) Triple("DEVICES", R.string.shortcut_devices, R.drawable.ic_devices) else Triple("COMPRESS", R.string.compress_files, R.drawable.ic_compress)
        val intent = Intent("icu.samoilov.archiver.$id").setClassName(app, "icu.samoilov.archiver.MainActivity")
        try {
            app.getSystemService(android.content.pm.ShortcutManager::class.java)?.dynamicShortcuts = listOf(android.content.pm.ShortcutInfo.Builder(app, id.lowercase())
                .setShortLabel(app.getString(label)).setIcon(android.graphics.drawable.Icon.createWithResource(app, icon)).setIntent(intent).build())
        } catch (_: IllegalStateException) { /* The phone is locked since its start. */ }
    }

    private fun start() {
        near = Near(Near.Status.Starting)
        val new = Talk()
        talk = new
        sent.clear()
        val bound = Addons.bridge(app)?.let { try { app.bindService(Intent().setComponent(it), new, Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT) } catch (_: SecurityException) { false } } == true
        if (!bound) { ended(new); return }
        say("name", name)
        say("kind", "mobile", Build.MODEL)
        say("words", app.getString(R.string.link_words))
        say("start")
        watch = model.viewModelScope.launch { while (isActive) { delay(10_000); say("networks") } }
    }

    private fun ended(old: Talk) {
        old.end()
        if (talk !== old) return
        val lost = near.parcels
        watch?.cancel()
        talk = null
        falls++
        near = Near(if (falls < 3) Near.Status.Starting else Near.Status.Failed)
        if (lost.isNotEmpty()) model.message = app.getString(R.string.link_broken, lost.first().name)
        model.viewModelScope.launch { delay(falls * 1000L); settle() }
    }

    private fun stop() {
        val old = talk ?: return
        talk = null
        watch?.cancel()
        near = Near()
        old.end()
    }

    /** A key that cannot be read stays so. With a new one this phone is a stranger to those it was paired with. */
    fun renew() {
        stop()
        forget = true
        near = Near(Near.Status.Starting)
        model.viewModelScope.launch { delay(1500); settle() }
    }

    fun close() { stop(); WorkService.also(app, null) }

    private fun say(vararg fields: String) { talk?.say(fields.joinToString("\t", postfix = "\n") { RustCore.escape(it) }.toByteArray()) }

    private fun take(line: String) {
        if (line.startsWith("wants\t")) {
            val (_, token, path) = line.split('\t').map(RustCore::unescape).takeIf { it.size >= 3 } ?: return
            talk?.give(token, path.takeIf(sent::hand))
            return
        }
        val (next, news) = near.take(line)
        (next.parcels - near.parcels.toSet()).filter { it.out && near.parcels.none { old -> old.id == it.id } }.forEach { sent.began(it.id) }
        if (news is Near.News.End) sent.ended(news.parcel.id)
        // Android keeps the announcements of others from an app without one more permission, so everybody is asked once.
        if (next.status == Near.Status.Ready && near.status != Near.Status.Ready) say("scan")
        near = next
        if (model.busy == null) near.parcels.firstOrNull { it.bytes > 0 }?.let { WorkService.progress(app, (it.done * 100 / it.bytes).toInt().coerceIn(0, 100)) }
        when (news) {
            is Near.News.Kept -> model.media.added(File(news.path))
            is Near.News.End -> { model.message = describe(news) + if (skipped > 0) " " + app.getString(R.string.link_skipped, skipped) else ""; skipped = 0; if (!news.parcel.out && news.done > 0) model.changed() }
            is Near.News.Paired -> model.message = app.getString(R.string.link_paired, news.name)
            is Near.News.Unmatched -> failed = app.getString(R.string.link_unmatched, news.name)
            is Near.News.Skipped -> skipped = news.count
            is Near.News.Scanned -> if (asked) { asked = false; if (news.found == 0) model.message = app.getString(R.string.link_scan_none) }
            is Near.News.Trouble -> model.message = when (news.what) {
                "find" -> app.getString(R.string.link_nobody)
                else -> app.getString(R.string.link_trouble, news.text)
            }
            null -> {}
        }
        settle()
    }

    private fun describe(end: Near.News.End): String {
        val name = end.parcel.name
        val files = app.resources.getQuantityString(R.plurals.files, end.done, end.done)
        return when {
            end.result == "whole" && end.parcel.out -> app.getString(R.string.link_sent, name, files)
            end.result == "whole" -> app.getString(R.string.link_received, files)
            end.result == "part" -> app.getString(R.string.link_part, name, end.done, end.count)
            end.result == "nothing" -> app.getString(R.string.link_nothing, name)
            end.result == "declined" && end.text == "pin" -> app.getString(R.string.link_pin, name)
            end.result == "declined" -> app.getString(R.string.link_declined, name)
            end.result == "busy" -> app.getString(R.string.link_busy, name)
            end.result == "refused" -> app.getString(R.string.link_refused, name)
            end.result == "silent" -> app.getString(R.string.link_silent, name)
            end.result == "stranger" -> app.getString(R.string.link_stranger, name)
            end.result == "changed" -> app.getString(R.string.link_changed, end.done, end.count)
            end.result == "unreadable" -> app.getString(R.string.link_unreadable, end.done, end.count)
            end.result == "room" -> app.getString(R.string.link_room, end.done, end.count)
            end.result == "cancelled" -> app.getString(R.string.link_cancelled, end.done, end.count)
            else -> app.getString(R.string.link_cut, name, end.done, end.count)
        }
    }

    // --- what a person does

    fun show(files: List<File>) { model.tools.show(LinkView(files)); settle() }

    /**
     * @param sure the person has been asked
     * @param seen the person saw that it is a new device, and its code
     */
    fun send(peer: Near.Peer, files: List<File>, sure: Boolean = false, seen: Boolean = true) {
        if (files.isEmpty()) return
        if (!sure && (peer.trust == Near.Trust.Open || peer.trust == Near.Trust.New && !seen)) { plain = peer to files; return }
        plain = null
        if (near.parcels.any { it.out && it.peer == peer.id }) { model.message = app.getString(R.string.link_one, peer.name); return }
        model.dropPicked()
        val to = talk ?: return
        model.viewModelScope.launch {
            val (all, left) = withContext(Dispatchers.IO) { outgoing(files) }
            if (talk !== to) return@launch
            if (all.isEmpty()) { model.message = app.getString(R.string.link_nothing_read); return@launch }
            sent.add(all.map { it.file.path })
            skipped = left
            say("send", peer.id)
            for (one in all) { say("=", one.size.toString(), one.time.toString(), one.name, one.file.path) }
            say("go")
        }
    }

    fun answer(offer: Near.Offer, yes: Boolean) {
        say(if (yes) "accept" else "decline", offer.id)
        near = near.copy(offers = near.offers.filter { it.id != offer.id })
    }
    fun cancel() = near.parcels.forEach(::cancel)
    fun cancel(parcel: Near.Parcel) = say("cancel", parcel.id)
    fun scan() { asked = true; say("scan") }
    fun find(address: String) = say("find", address.trim())
    fun pair(peer: Near.Peer) = say("pair", peer.id)
    fun unpair(id: String) = say("unpair", id)
    fun match(yes: Boolean) {
        val pairing = near.pairing ?: return
        say("match", pairing.peer, if (yes) "yes" else "no")
        near = near.copy(pairing = if (yes) pairing.copy(said = true) else null)
    }

    private companion object {
        /** The same numbers as in LinkService.java. */
        const val START = IBinder.FIRST_CALL_TRANSACTION
        const val GIVE = IBinder.FIRST_CALL_TRANSACTION + 1
    }
}
