package icu.samoilov.archiver.bridge.net

import java.io.Closeable
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Finds other devices. Hearing multicast needs a permission this app does not ask for, and without it many phones drop
 * what comes in. So the announcements we send matter more: others answer them over HTTP, straight to the [Receiver].
 */
internal class Discovery(private val client: Client, private val me: () -> Device, private val found: (Peer) -> Unit) : Closeable {
    private val group = InetAddress.getByAddress(byteArrayOf(224.toByte(), 0, 0, 167.toByte()))
    // Announcements may be forged by the thousand: two at a time get an answer, a few wait, the rest are dropped.
    private val answers = ThreadPoolExecutor(1, 2, 5, TimeUnit.SECONDS, LinkedBlockingQueue(8))
    private var ear: MulticastSocket? = null
    private var joined = emptySet<InetAddress>()
    private var closed = false
    val listening @Synchronized get() = ear != null

    /** Called every few seconds while the screen is open. */
    @Synchronized fun announce(networks: List<Network>) {
        // One may still be on its way when the screen is left.
        if (closed) return
        listen(networks)
        val data = Json.write(me().json(announce = true)).toByteArray()
        for (network in networks) say(network, data)
    }

    private fun say(network: Network, data: ByteArray) = try {
        MulticastSocket(InetSocketAddress(network.address, 0)).use { it.networkInterface = network.card; it.timeToLive = 1; it.send(DatagramPacket(data, data.size, group, PORT)) }
    } catch (_: IOException) {}

    private fun listen(networks: List<Network>) {
        val addresses = networks.map { it.address }.toSet()
        if (addresses == joined && ear != null) return
        ear?.let(::quietly); ear = null; joined = addresses
        if (networks.isEmpty()) return
        try {
            val socket = MulticastSocket(null as java.net.SocketAddress?)
            ear = socket
            socket.reuseAddress = true
            // Bound to the group and not to this phone, so nothing but multicast gets in.
            socket.bind(InetSocketAddress(group, PORT))
            for (network in networks) try { socket.joinGroup(InetSocketAddress(group, PORT), network.card) } catch (_: IOException) {}
            Thread({ hear(socket) }, "discovery").apply { isDaemon = true }.start()
        } catch (_: IOException) { ear?.let(::quietly) /* Another app holds the port. Announcing still works. */ }
    }

    private fun hear(socket: DatagramSocket) {
        val packet = DatagramPacket(ByteArray(4096), 4096)
        while (!socket.isClosed) {
            try { packet.length = 4096; socket.receive(packet) } catch (_: IOException) { if (socket.isClosed) return; Thread.sleep(200); continue }
            val (peer, asks) = heard(packet.data.copyOf(packet.length), packet.address) ?: continue
            found(peer)
            if (asks) try { answers.execute { try { client.meet(me(), peer) } catch (_: IOException) {} } } catch (_: RejectedExecutionException) {}
        }
    }

    /** The device in a datagram, and whether it wants an answer. */
    fun heard(data: ByteArray, from: InetAddress): Pair<Peer, Boolean>? = try {
        val json = Json.read(data.toString(Charsets.UTF_8)) as? Map<*, *>
        val device = Device.read(json)
        if (!isLocal(from) || device.fingerprint.isEmpty() || device.fingerprint == me().fingerprint) null else Peer(from, device) to (json?.get("announce") == true)
    } catch (_: Json.Bad) { null }

    @Synchronized override fun close() { closed = true; ear?.let(::quietly); ear = null; answers.shutdownNow() }
}

/** Every other address of our own /24. */
internal fun neighbours(networks: List<Network>): List<InetAddress> {
    val own = networks.map { it.address }.toSet()
    return networks.map { it.address.address.toList().take(3) }.distinct().take(2).flatMap { net -> (1..254).map { InetAddress.getByAddress((net + it.toByte()).toByteArray()) } }.filter { it !in own }
}

/** Asks all these addresses, for networks that swallow multicast. Encrypted first, and plain only where that failed. An interrupt ends it. */
internal fun scan(client: Client, me: Device, addresses: List<InetAddress>, port: Int, found: (Peer) -> Unit, step: (Float) -> Unit) {
    val threads = Executors.newFixedThreadPool(32)
    try {
        val jobs = addresses.map { address -> threads.submit(Callable { lookAt(client, me, address, port, 700)?.let(found) }) }
        jobs.forEachIndexed { i, job -> try { job.get() } catch (_: ExecutionException) { /* nobody there */ }; step((i + 1f) / jobs.size) }
    } finally { threads.shutdownNow() }
}

internal fun lookAt(client: Client, me: Device, address: InetAddress, port: Int, connect: Int): Peer? {
    // Most addresses are empty: find that out once.
    try { java.net.Socket().use { it.connect(InetSocketAddress(address, port), connect) } } catch (_: IOException) { return null }
    val nobody = Device("?", null, null, "", port)
    if (Thread.currentThread().isInterrupted) return null
    client.meet(me, Peer(address, nobody), connect, first = true)?.let { return it }
    return if (Thread.currentThread().isInterrupted) null else client.meet(me, Peer(address, nobody.copy(secure = false)), connect)
}
