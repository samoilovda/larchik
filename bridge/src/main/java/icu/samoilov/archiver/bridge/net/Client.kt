package icu.samoilov.archiver.bridge.net

import java.io.Closeable
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket

/** The certificate is not the one that was announced. */
internal class WrongDevice : IOException("another device")

/** Closing the socket is the only thing that ends a blocked read or write, so whoever may have to stop a call holds this. */
internal class Line : Closeable {
    private var socket: Socket? = null
    @Volatile var closed = false
        private set

    @Synchronized fun hold(new: Socket) { socket = new; if (closed) { quietly(new); throw IOException("stopped") } }
    @Synchronized override fun close() { closed = true; socket?.let(::quietly) }
}

internal fun quietly(what: Closeable) { try { what.close() } catch (_: Exception) {} }

internal class Client(private val identity: Identity, private val clock: ScheduledExecutorService, private val allowed: (InetAddress) -> Boolean = ::isLocal) {
    class Answer(val code: Int, val text: String, val shown: String?)

    /**
     * [within] bounds the whole call, for the short ones nobody watches. Our own certificate goes along when asked for,
     * so that another Bridge can tell who it is. An encrypted peer without a fingerprint is refused: any certificate would do.
     * Only a [first] meeting, where the user named the address, goes without.
     */
    fun call(peer: Peer, path: String, line: Line = Line(), wait: Int = 10_000, connect: Int = 5000, within: Long? = null, first: Boolean = false, length: Long = 0, type: String = "application/json", body: (OutputStream) -> Unit = {}): Answer {
        if (!allowed(peer.address)) throw IOException("not a local address")
        if (peer.device.secure && peer.device.fingerprint.isEmpty() && !first) throw IOException("no fingerprint")
        val end = try { within?.let { clock.schedule({ line.close() }, it, TimeUnit.MILLISECONDS) } } catch (_: RejectedExecutionException) { throw IOException("closed") }
        val raw = Socket()
        try {
            line.hold(raw)
            raw.connect(InetSocketAddress(peer.address, peer.device.port), connect)
            raw.soTimeout = wait
            raw.tcpNoDelay = true
            val host = peer.address.hostAddress
            var shown: String? = null
            val socket = if (!peer.device.secure) raw else {
                val pin = Pin(peer.device.fingerprint.ifEmpty { null })
                val tls = identity.context(pin).socketFactory.createSocket(raw, host, peer.device.port, true) as SSLSocket
                try { tls.startHandshake() } catch (e: IOException) { throw if (pin.wrong) WrongDevice() else e }
                shown = tls.session.shown() ?: throw WrongDevice()
                tls
            }
            val out = socket.getOutputStream()
            val sent = try {
                out.write("POST $path HTTP/1.1\r\nHost: $host:${peer.device.port}\r\nContent-Type: $type\r\nContent-Length: $length\r\nConnection: close\r\n\r\n".toByteArray())
                body(out)
                out.flush()
                null
            } catch (e: IOException) { e }
            // A refusal often comes before all is sent, and says more than the broken connection.
            if (sent != null && (line.closed || sent is Changed)) throw sent
            val reply = try { Reply.read(socket.getInputStream(), 1 shl 20) } catch (e: IOException) { throw sent ?: e }
            return Answer(reply.code, reply.text, shown)
        } finally { end?.cancel(false); quietly(raw) }
    }

    fun post(peer: Peer, path: String, json: Any?, line: Line = Line(), wait: Int = 10_000, connect: Int = 5000, within: Long? = null, first: Boolean = false): Answer {
        val body = json?.let { Json.write(it).toByteArray() } ?: ByteArray(0)
        return call(peer, API + path, line, wait, connect, within, first, body.size.toLong()) { it.write(body) }
    }

    /** Says hello and learns who is there. At a [first] meeting the fingerprint is not known before; it is always taken from the certificate, not from the words. */
    fun meet(me: Device, peer: Peer, connect: Int = 3000, first: Boolean = false): Peer? = try {
        val answer = post(peer, "/register", me.json(), wait = 4000, connect = connect, within = 6000, first = first)
        if (answer.code != 200) null else Device.read(Json.read(answer.text)).let { told ->
            Peer(peer.address, told.copy(fingerprint = answer.shown ?: told.fingerprint, port = peer.device.port, secure = peer.device.secure))
        }
    } catch (e: WrongDevice) { throw e } catch (_: IOException) { null } catch (_: Json.Bad) { null }
}
