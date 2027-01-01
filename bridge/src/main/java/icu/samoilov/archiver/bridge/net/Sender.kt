package icu.samoilov.archiver.bridge.net

import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

internal interface Outgoing {
    val name: String
    val size: Long
    val type: String
    fun open(): InputStream
}

/** The file is not as long as it was when it was announced. */
internal class Changed : IOException("the file has changed")

internal sealed interface Outcome {
    /** All the other side chose. It may take fewer than were offered. */
    data class Sent(val count: Int, val total: Int) : Outcome
    data class Broken(val count: Int, val total: Int) : Outcome
    /** A certificate other than the announced one, at the start or after [count] files. */
    data class Stranger(val count: Int, val total: Int) : Outcome
    /** Agreed, and then there was nothing to send: LocalSend says so when all files are unticked. */
    data object Nothing : Outcome
    data object Refused : Outcome
    data object Busy : Outcome
    data object Locked : Outcome
    data object Unreachable : Outcome
    /** It answered, but could not go on. */
    data object Failed : Outcome
    data object TooOften : Outcome
    data object Cancelled : Outcome
}

/** One sending of files to one device. */
internal class Sender(private val client: Client, private val me: Device, private val peer: Peer, private val files: List<Outgoing>, private val patience: Int = 180_000) {
    private val line = Line()
    private val bytes = AtomicLong()
    @Volatile private var session: String? = null
    @Volatile var accepted = false
        private set
    @Volatile var current = 0
        private set
    val sent get() = bytes.get()
    @Volatile var total = files.sumOf { it.size }
        private set

    fun cancel() = line.close()

    /** The other side said it stops. Only the one we are sending to may, and only with the right session. */
    fun cancelled(by: InetAddress, id: String?): Boolean = (by == peer.address && session != null && id == session).also { if (it) line.close() }

    fun send(): Outcome {
        val outcome = try { transfer() } catch (_: WrongDevice) { Outcome.Stranger(0, files.size) } catch (_: IOException) { Outcome.Unreachable } catch (_: Json.Bad) { Outcome.Failed }
        if (!line.closed) return outcome
        // The closed connection already tells a Bridge. LocalSend waits for these words.
        try { client.post(peer, "/cancel" + session?.let { "?sessionId=" + encode(it) }.orEmpty(), null, wait = 2000, connect = 2000, within = 3000) } catch (_: IOException) {}
        return Outcome.Cancelled
    }

    private fun transfer(): Outcome {
        val ids = files.map { UUID.randomUUID().toString() }
        val answer = client.post(peer, "/prepare-upload", mapOf("info" to me.json(), "files" to files.withIndex().associate { (i, file) ->
            ids[i] to mapOf("id" to ids[i], "fileName" to file.name, "size" to file.size, "fileType" to file.type)
        }), line, wait = patience)
        when (answer.code) { 200 -> {}; 204 -> return Outcome.Nothing; 401 -> return Outcome.Locked; 403 -> return Outcome.Refused; 409 -> return Outcome.Busy; 429 -> return Outcome.TooOften; else -> return Outcome.Failed }
        val map = Json.read(answer.text) as? Map<*, *> ?: throw Json.Bad("no session")
        val id = (map["sessionId"] as? String)?.takeIf { it.length <= 512 } ?: throw Json.Bad("no session")
        val tokens = map["files"] as? Map<*, *> ?: throw Json.Bad("no tokens")
        // From here on the certificate has to stay the one that took the offer, also when the address was typed by hand.
        val same = if (answer.shown == null) peer else peer.copy(device = peer.device.copy(fingerprint = answer.shown))
        session = id
        val chosen = files.indices.mapNotNull { i -> (tokens[ids[i]] as? String)?.takeIf { it.length <= 512 }?.let { i to it } }
        if (chosen.isEmpty()) return Outcome.Nothing
        total = chosen.sumOf { (i) -> files[i].size }
        accepted = true
        var done = 0
        for ((i, token) in chosen) {
            val file = files[i]
            current = i
            val before = sent
            val code = try { upload(same, file, "$API/upload?sessionId=${encode(id)}&fileId=${encode(ids[i])}&token=${encode(token)}") }
                catch (_: Changed) { bytes.set(before); continue }
                catch (_: WrongDevice) { return Outcome.Stranger(done, files.size) }
                catch (_: IOException) { return Outcome.Broken(done, files.size) }
            if (code in 200..299) { done++; bytes.set(before + file.size) } else { bytes.set(before); if (code == 403 || code == 409) return Outcome.Broken(done, files.size) }
        }
        return if (done == chosen.size) Outcome.Sent(done, files.size) else Outcome.Broken(done, files.size)
    }

    private fun more(input: InputStream) = try { input.read() >= 0 } catch (_: Exception) { true }

    private fun upload(peer: Peer, file: Outgoing, path: String): Int {
        // A provider may also fail with what it likes, and that is a file that cannot be read.
        val input = try { file.open() } catch (_: Exception) { throw Changed() }
        return input.use { client.call(peer, path, line, wait = 60_000, length = file.size, type = "application/octet-stream") { out ->
            val buffer = ByteArray(64 * 1024)
            var left = file.size
            while (true) {
                val n = try { input.read(buffer) } catch (_: Exception) { throw Changed() }
                if (n < 0) break
                left -= n
                // Found out before the last bytes leave: a file that grew must not arrive as a whole one.
                if (left < 0 || left == 0L && more(input)) throw Changed()
                out.write(buffer, 0, n)
                bytes.addAndGet(n.toLong())
            }
            if (left != 0L) throw Changed()
        }.code }
    }
}
