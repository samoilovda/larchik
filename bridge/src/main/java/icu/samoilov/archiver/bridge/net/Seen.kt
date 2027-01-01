package icu.samoilov.archiver.bridge.net

/** A device in the list. With [stays] it was found on the user's word, by address or by a search, and is not expected to answer announcements. */
internal class Seen(val peer: Peer, val at: Long, val stays: Boolean)

/** What makes two entries the same device. The list on the screen needs it to be unique. */
internal val Peer.key get() = "${address.hostAddress} ${device.fingerprint}"

/** The list with this device in it: in its old place if it was there, otherwise last, or [first] when the user has just asked for it. */
internal fun List<Seen>.with(new: Seen, first: Boolean = false, most: Int = 50): List<Seen> {
    fun Seen.same() = peer.key == new.peer.key
    fun Seen.downgraded() = peer.device.secure && !new.peer.device.secure
    // Anyone can send a datagram in this device's name saying it gave up encryption.
    if (any { it.same() && it.downgraded() }) return this
    val old = filter { it.same() || new.stays && it.peer.address == new.peer.address && it.peer.device.port == new.peer.device.port && !it.downgraded() }
    // Invented devices must not grow the list without end.
    if (old.isEmpty() && size >= most && !first) return this
    val seen = Seen(new.peer, new.at, new.stays || old.any { it.stays })
    return when {
        first -> listOf(seen) + (this - old.toSet())
        old.isEmpty() -> this + seen
        else -> mapNotNull { if (it === old[0]) seen else if (it in old) null else it }
    }
}
