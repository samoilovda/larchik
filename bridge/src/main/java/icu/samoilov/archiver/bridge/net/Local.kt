package icu.samoilov.archiver.bridge.net

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface

/** A private, link-local or unique-local address. This phone itself is not a peer either. */
internal fun isLocal(address: InetAddress): Boolean = when (address) {
    is Inet4Address -> address.isSiteLocalAddress || address.isLinkLocalAddress
    is Inet6Address -> address.isLinkLocalAddress || (address.address[0].toInt() and 0xFE) == 0xFC
    else -> false
}

internal class Network(val card: NetworkInterface, val address: Inet4Address)

/** Operators give private addresses too, and a VPN leads far away: neither is the Wi-Fi of this room. */
private val distant = listOf("rmnet", "ccmni", "pdp", "ppp", "tun", "tap", "clat", "v4-", "ipsec", "wg", "seth")

/** Where to listen and announce. The protocol finds devices over IPv4 only, so that is all that is opened. */
internal fun networks(): List<Network> = try {
    NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().filter { card -> card.isUp && !card.isLoopback && !card.isPointToPoint && distant.none { card.name.startsWith(it) } }
        .flatMap { card -> card.inetAddresses.toList().filterIsInstance<Inet4Address>().filter(::isLocal).map { Network(card, it) } }
} catch (_: Exception) { emptyList() }

/** "192.168.1.5" or "192.168.1.5:53317". Names are not looked up: that would ask a server on the internet. */
internal fun typedAddress(text: String): Pair<InetAddress, Int>? {
    val match = Regex("""(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})(?::(\d{1,5}))?""").matchEntire(text.trim()) ?: return null
    val bytes = match.groupValues.subList(1, 5).map { it.toInt().takeIf { n -> n <= 255 } ?: return null }
    val port = match.groupValues[5].ifEmpty { "$PORT" }.toInt().takeIf { it in 1..65535 } ?: return null
    val address = InetAddress.getByAddress(ByteArray(4) { bytes[it].toByte() })
    return if (isLocal(address)) address to port else null
}
