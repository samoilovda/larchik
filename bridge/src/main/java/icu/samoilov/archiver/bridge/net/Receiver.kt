package icu.samoilov.archiver.bridge.net

import java.io.BufferedInputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLSocket

/** Where the files go. A file that was not committed leaves nothing behind. */
internal interface Store {
    fun free(): Long
    fun create(name: String): Sink
}

internal interface Sink {
    val output: OutputStream
    fun commit()
    fun discard()
}

/** Times are in milliseconds. */
internal class Limits(val head: Long = 15_000, val read: Int = 20_000, val answer: Long = 120_000, val idle: Long = 60_000, val json: Int = 2 shl 20, val files: Int = 1000,
    val connections: Int = 24, val perAddress: Int = 8, val tries: Int = 3)

internal enum class End { Done, ByUs, ByThem, Broken }

/** Called from the threads of the server and often under its lock: take note and return. */
internal interface Listener {
    fun met(peer: Peer) {}
    fun asked(offer: Offer)
    fun withdrawn(offer: Offer) {}
    fun started(offer: Offer) {}
    fun ended(offer: Offer, saved: Int, how: End) {}
    fun noRoom(offer: Offer) {}
    fun cancelled(by: InetAddress, id: String?) {}
}

/**
 * The server side of LocalSend v2. Every peer is taken for hostile: it can make a request appear on the screen, and nothing more
 * until the user accepts. After that it can write exactly the files it named, no longer than it said, from the address that asked.
 */
internal class Receiver(private val identity: Identity, private val store: Store, private val listener: Listener, private val clock: ScheduledExecutorService,
    private val limits: Limits = Limits(), private val allowed: (InetAddress) -> Boolean = ::isLocal, private val me: () -> Device) : Closeable {

    /** A request on the screen. No longer the one in [asking] means it was answered, or called off if there is no [verdict]. */
    private class Question(val offer: Offer) { var verdict: Boolean? = null }
    private class Item(val file: Announced, val token: String) { var state = 0 }
    private class Session(val offer: Offer, val id: String, val items: Map<String, Item>) {
        val bytes = AtomicLong()
        val sockets = HashSet<Socket>()
        var saved = 0
        var over = false
        @Volatile var touched = System.nanoTime()
        @Volatile var current = offer.files[0].name
    }

    private val random = SecureRandom()
    private val servers = HashMap<InetAddress, ServerSocket>()
    private val open = HashSet<Socket>()
    private val each = ConcurrentHashMap<InetAddress, Int>()
    /** How often an address has come to the screen without being accepted. */
    private val tries = HashMap<InetAddress, Int>()
    private var sending = false
    private val threads = ThreadPoolExecutor(0, limits.connections, 10, TimeUnit.SECONDS, SynchronousQueue())
    private val reaper = clock.scheduleWithFixedDelay(::reap, 2, 2, TimeUnit.SECONDS)
    private val lock = Any()
    private var asking: Question? = null
    @Volatile private var session: Session? = null
    private var closed = false
    @Volatile var port = 0
        private set

    // For the screen, so without the lock: saving a file may hold it for a while.
    val received get() = session?.bytes?.get() ?: 0
    val current get() = session?.current

    /** One transfer at a time, in either direction: before sending, this keeps requests out. False when one is here already, on the screen or about to be. */
    fun claim(): Boolean = synchronized(lock) { if (closed || sending || asking != null || session != null) false else { sending = true; true } }
    fun release() = synchronized(lock) { sending = false }

    /** Listens on these addresses and no others; calling it again follows a change of networks. Another LocalSend on this phone may have taken the usual port. */
    fun listen(addresses: Collection<InetAddress>, first: Int = PORT) = synchronized(lock) {
        if (closed) return
        servers.entries.removeAll { (address, server) -> (address !in addresses || server.isClosed).also { if (it) quietly(server) } }
        for (address in addresses - servers.keys) {
            for (candidate in if (port != 0) listOf(port) else if (first == 0) listOf(0) else (first..first + 9).toList()) {
                val server = ServerSocket()
                try { server.reuseAddress = true; server.bind(InetSocketAddress(address, candidate), 16) } catch (_: IOException) { quietly(server); continue }
                port = server.localPort
                servers[address] = server
                Thread({ accept(server) }, "accept").apply { isDaemon = true }.start()
                break
            }
        }
        if (servers.isEmpty()) port = 0
    }

    private fun accept(server: ServerSocket) {
        while (!server.isClosed) {
            val socket = try { server.accept() } catch (_: IOException) { if (server.isClosed) return; Thread.sleep(50); continue }
            val from = socket.inetAddress
            if (!allowed(from) || each.merge(from, 1, Int::plus)!! > limits.perAddress) { if (allowed(from)) leave(from); quietly(socket); continue }
            try { threads.execute { try { serve(socket) } catch (_: Exception) {} finally { quietly(socket); synchronized(lock) { open -= socket }; leave(from) } } }
            catch (_: RejectedExecutionException) { quietly(socket); leave(from) }
        }
    }

    private fun leave(address: InetAddress) { each.computeIfPresent(address) { _, n -> if (n > 1) n - 1 else null } }

    private fun serve(raw: Socket) {
        synchronized(lock) { if (closed) return; open += raw }
        // One clock for the handshake, the headers and a short body: a byte now and then does not stop it.
        val end = clock.schedule({ quietly(raw) }, limits.head, TimeUnit.MILLISECONDS)
        raw.soTimeout = limits.read
        raw.tcpNoDelay = true
        val tls = identity.context(Pin(null)).socketFactory.createSocket(raw, raw.inetAddress.hostAddress, raw.port, true) as SSLSocket
        tls.useClientMode = false
        tls.wantClientAuth = true
        tls.startHandshake()
        val input = BufferedInputStream(tls.inputStream, 64 * 1024)
        val out = tls.outputStream
        try {
            val request = Request.read(input)
            val body = Body(input, request.head)
            if (request.head.fields["expect"]?.lowercase() == "100-continue") { out.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray()); out.flush() }
            answer(request, body, raw, tls, input, out, end)
        } catch (e: Refusal) { refuse(out, input, tls, e.code) } catch (_: Json.Bad) { refuse(out, input, tls, 400) } finally { end.cancel(false) }
    }

    /** Closing with unread bytes would throw the answer away, so a little of what still comes is read first. */
    private fun refuse(out: OutputStream, input: InputStream, socket: Socket, code: Int) {
        reply(out, code)
        try {
            socket.soTimeout = 300
            val until = System.nanoTime() + 1_000_000_000
            val buffer = ByteArray(16 * 1024)
            while (System.nanoTime() < until && input.read(buffer) >= 0) { /* dropped */ }
        } catch (_: IOException) {}
    }

    private fun answer(request: Request, body: Body, raw: Socket, tls: SSLSocket, input: InputStream, out: OutputStream, end: ScheduledFuture<*>) {
        val from = raw.inetAddress
        val path = request.path.takeIf { it.startsWith("$API/") }?.removePrefix(API) ?: throw Refusal(404, "no such path")
        if (request.method != if (path == "/info") "GET" else "POST") throw Refusal(if (path in setOf("/info", "/register", "/prepare-upload", "/upload", "/cancel")) 405 else 404, "the method")
        when (path) {
            "/info" -> reply(out, 200, me().json())
            "/register" -> {
                val device = Device.read(Json.read(body.text(16 * 1024)))
                reply(out, 200, me().json())
                // Without a fingerprint there would be nothing to hold its certificate against later.
                if (device.fingerprint.isNotEmpty() && device.fingerprint != identity.fingerprint) listener.met(Peer(from, device))
            }
            "/prepare-upload" -> {
                val text = body.text(limits.json)
                end.cancel(false)
                prepare(Offer.read(text, from, tls.session.shown(), limits.files), tls, input, out)
            }
            "/upload" -> { end.cancel(false); upload(request.query, body, raw, from); reply(out, 200) }
            "/cancel" -> { cancel(from, request.query["sessionId"]); reply(out, 200) }
            else -> throw Refusal(404, "no such path")
        }
    }

    private fun prepare(offer: Offer, socket: Socket, input: InputStream, out: OutputStream) {
        val question = Question(offer)
        val fits = offer.size < store.free()
        synchronized(lock) {
            if (closed || asking != null || session != null || sending) throw Refusal(409, "busy")
            // Declined, called off, unanswered or too big: after three in a row without a yes, this address does not get to the screen again.
            if ((tries[offer.from.address] ?: 0) >= limits.tries) throw Refusal(429, "too many requests")
            tries.merge(offer.from.address, 1, Int::plus)
            if (fits) { asking = question; listener.asked(offer) }
        }
        if (!fits) { listener.noRoom(offer); throw Refusal(500, "no room") }
        if (!(wait(question, socket, input) ?: run { listener.withdrawn(offer); return })) throw Refusal(403, "declined")
        val accepted = synchronized(lock) { session?.takeIf { it.offer === offer } } ?: throw Refusal(403, "cancelled")
        try { socket.soTimeout = limits.read; reply(out, 200, mapOf("sessionId" to accepted.id, "files" to accepted.items.mapValues { it.value.token })) }
        catch (e: IOException) { finish(accepted, End.Broken); throw e }
    }

    /** Null when nobody answered in time or the other side went away. The connection is watched meanwhile, or the question would outlive the one who asked. */
    private fun wait(question: Question, socket: Socket, input: InputStream): Boolean? {
        val until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(limits.answer)
        socket.soTimeout = 200
        var junk = 0
        while (true) {
            synchronized(lock) {
                if (asking !== question) return question.verdict
                if (System.nanoTime() > until) { asking = null; return null }
            }
            val gone = try { input.read() < 0 || ++junk > 1024 } catch (_: SocketTimeoutException) { false } catch (_: IOException) { true }
            if (gone) synchronized(lock) {
                if (asking === question) { asking = null; return null }
                // Accepted in the very moment the other side left.
                session?.takeIf { it.offer === question.offer }?.let { finish(it, End.Broken) }
                return null
            }
        }
    }

    /** The user's decision, and the only way to a session. False when the request is no longer there. */
    fun decide(offer: Offer, yes: Boolean): Boolean = synchronized(lock) {
        val question = asking?.takeIf { it.offer === offer } ?: return false
        asking = null
        question.verdict = yes
        if (yes) { tries -= offer.from.address; session = Session(offer, secret(), offer.files.associate { it.id to Item(it, secret()) }); listener.started(offer) }
        true
    }

    private fun secret() = ByteArray(16).also(random::nextBytes).joinToString("") { "%02x".format(it) }
    private fun same(a: String, b: String?) = b != null && MessageDigest.isEqual(a.toByteArray(), b.toByteArray())

    private fun upload(query: Map<String, String>, body: Body, raw: Socket, from: InetAddress) {
        val (session, item) = synchronized(lock) {
            val session = session?.takeIf { it.offer.from.address == from && same(it.id, query["sessionId"]) } ?: throw Refusal(403, "no such session")
            val item = session.items[query["fileId"]]?.takeIf { same(it.token, query["token"]) } ?: throw Refusal(403, "no such file")
            if (item.state != 0) throw Refusal(403, "already sent")
            item.state = 1
            session.sockets += raw
            session.current = item.file.name
            session to item
        }
        var sink: Sink? = null
        var count = 0L
        try {
            val size = item.file.size
            if (body.length != null && body.length != size) throw Refusal(if (body.length > size) 413 else 400, "not the length that was announced")
            val sum = item.file.sha256?.let { MessageDigest.getInstance("SHA-256") }
            val made = try { store.create(item.file.name) } catch (_: Exception) { throw Refusal(500, "cannot save") }
            sink = made
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = body.read(buffer)
                if (n < 0) break
                if (count + n > size) throw Refusal(413, "longer than announced")
                try { made.output.write(buffer, 0, n) } catch (_: IOException) { throw Refusal(500, "cannot save") }
                sum?.update(buffer, 0, n)
                count += n
                session.bytes.addAndGet(n.toLong())
                session.touched = System.nanoTime()
            }
            if (count != size) throw Refusal(400, "shorter than announced")
            if (sum != null && sum.digest().joinToString("") { "%02x".format(it) } != item.file.sha256) throw Refusal(422, "the checksum")
            synchronized(lock) {
                if (session.over) throw Refusal(403, "cancelled")
                try { made.output.close(); made.commit() } catch (_: Exception) { throw Refusal(500, "cannot save") }
                sink = null
                session.saved++
            }
        } catch (e: Exception) { session.bytes.addAndGet(-count); throw e } finally {
            sink?.let { quietly(it.output); try { it.discard() } catch (_: Exception) {} }
            synchronized(lock) { item.state = 2; session.sockets -= raw; session.touched = System.nanoTime(); if (session.items.values.all { it.state == 2 }) finish(session, if (session.saved == session.items.size) End.Done else End.Broken) }
        }
    }

    private fun cancel(from: InetAddress, id: String?) {
        synchronized(lock) {
            val session = session
            // Before the answer the other side has no session to name yet.
            if (asking?.offer?.from?.address == from) { asking = null; return }
            if (session != null && session.offer.from.address == from && same(session.id, id)) { finish(session, End.ByThem); return }
        }
        listener.cancelled(from, id)
    }

    /** Stops what is coming in. Files that had arrived whole stay. Returns the session to tell the other side about. */
    fun cancel(): Pair<Peer, String>? = synchronized(lock) { session?.let { finish(it, End.ByUs); it.offer.from to it.id } }

    private fun finish(session: Session, how: End) {
        synchronized(lock) {
            if (session.over) return
            session.over = true
            if (this.session === session) this.session = null
            if (how != End.Done) session.sockets.forEach(::quietly)
        }
        listener.ended(session.offer, session.saved, how)
    }

    /** A sender that left without a word must not keep others out. */
    private fun reap() = synchronized(lock) {
        session?.let { if (it.sockets.isEmpty() && System.nanoTime() - it.touched > TimeUnit.MILLISECONDS.toNanos(limits.idle)) finish(it, End.Broken) }
        Unit
    }

    override fun close() {
        synchronized(lock) {
            closed = true
            servers.values.forEach(::quietly); servers.clear()
            asking = null
            session?.let { finish(it, End.ByUs) }
            open.forEach(::quietly)
        }
        reaper.cancel(false)
        threads.shutdown()
    }
}
