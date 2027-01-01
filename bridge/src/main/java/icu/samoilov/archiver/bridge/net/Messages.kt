package icu.samoilov.archiver.bridge.net

import java.net.InetAddress

internal const val PORT = 53317
internal const val API = "/api/localsend/v2"

/** What a device says about itself. Nothing in it is proved: only the fingerprint is, once a TLS connection has shown that certificate. */
internal data class Device(val alias: String, val model: String?, val type: String?, val fingerprint: String, val port: Int = PORT, val secure: Boolean = true) {
    fun json(announce: Boolean? = null): Map<String, Any?> = buildMap {
        put("alias", alias); put("version", "2.0"); put("deviceModel", model); put("deviceType", type); put("fingerprint", fingerprint)
        put("port", port); put("protocol", if (secure) "https" else "http"); put("download", false)
        if (announce != null) put("announce", announce)
    }

    companion object {
        fun read(json: Any?): Device {
            val map = json as? Map<*, *> ?: throw Json.Bad("no device")
            val secure = when (map["protocol"]) { null, "https" -> true; "http" -> false; else -> throw Json.Bad("an unknown protocol") }
            val port = (map["port"] ?: PORT.toLong()) as? Long ?: throw Json.Bad("no port")
            if (port !in 1..65535) throw Json.Bad("no such port")
            val print = (map["fingerprint"] as? String).orEmpty()
            return Device(safeText((map["alias"] as? String).orEmpty()).ifEmpty { "?" }, (map["deviceModel"] as? String)?.let { safeText(it, 40) }?.ifEmpty { null },
                (map["deviceType"] as? String)?.takeIf { it in setOf("mobile", "desktop", "web", "headless", "server") },
                normal(print).ifEmpty { if (secure) "" else print.filter { it.isLetterOrDigit() || it in "-_" }.take(64) }, port.toInt(), secure)
        }
    }
}

/** Some write a fingerprint in capitals, some put colons in. Anything that is not a SHA-256 comes out empty and matches nothing. */
internal fun normal(print: String): String = print.take(200).filter { it != ':' && it != ' ' }.lowercase().takeIf { it.length == 64 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }.orEmpty()

/** The part of a fingerprint people can compare by eye: 64 bits, too many to find a second key for by trying. */
internal fun shortCode(print: String): String = print.take(16).uppercase().chunked(4).joinToString(" ")

internal data class Peer(val address: InetAddress, val device: Device)

internal class Announced(val id: String, val name: String, val size: Long, val sha256: String?)

/** What someone wants to send. [proved] is the fingerprint of the certificate they showed, if they showed one: LocalSend itself does not. */
internal class Offer(val from: Peer, val proved: String?, val files: List<Announced>) {
    val size = files.sumOf { it.size }

    companion object {
        fun read(text: String, address: InetAddress, proved: String?, most: Int): Offer {
            val map = Json.read(text) as? Map<*, *> ?: throw Json.Bad("no request")
            val files = map["files"] as? Map<*, *> ?: throw Json.Bad("no files")
            if (files.isEmpty() || files.size > most) throw Json.Bad("the number of files")
            val entries = files.map { (key, value) -> key as String to (value as? Map<*, *> ?: throw Json.Bad("no file")) }
            val names = distinct(entries.map { (_, file) -> safeName(file["fileName"] as? String ?: throw Json.Bad("no name")) })
            var total = 0L
            val read = entries.mapIndexed { i, (id, file) ->
                if (id.isEmpty() || id.length > 256 || (file["id"] ?: id) != id) throw Json.Bad("the id of a file")
                val size = file["size"] as? Long ?: throw Json.Bad("no size")
                if (size < 0 || size > Long.MAX_VALUE - total) throw Json.Bad("the size")
                total += size
                val sum = (file["sha256"] as? String)?.ifEmpty { null }
                if (sum != null && normal(sum).isEmpty()) throw Json.Bad("the checksum")
                Announced(id, names[i], size, sum?.let(::normal))
            }
            return Offer(Peer(address, Device.read(map["info"])), proved, read)
        }
    }
}
