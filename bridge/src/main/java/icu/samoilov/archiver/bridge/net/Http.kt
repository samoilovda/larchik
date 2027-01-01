package icu.samoilov.archiver.bridge.net

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** Ends a request with this HTTP code. */
internal class Refusal(val code: Int, what: String) : IOException(what)

/**
 * The piece of HTTP/1.1 both sides need, one request per connection. Every length is bounded here; the time is bounded by
 * who owns the socket, since a header sent one byte a second never looks too long.
 */
internal class Head(val first: String, val fields: Map<String, String>) {
    companion object {
        private const val LINE = 8192
        private const val LINES = 64
        private const val ALL = 32 * 1024

        fun read(input: InputStream): Head {
            val first = line(input, LINE)
            val fields = HashMap<String, String>()
            var size = first.length
            while (true) {
                val line = line(input, LINE)
                if (line.isEmpty()) return Head(first, fields)
                size += line.length
                if (size > ALL || fields.size >= LINES) throw Refusal(431, "too many headers")
                val colon = line.indexOf(':')
                if (colon <= 0 || line[0] == ' ' || line[0] == '\t' || line[colon - 1] == ' ') throw Refusal(400, "a broken header")
                // A length given twice is a way to make two programs see two different requests.
                if (fields.put(line.take(colon).lowercase(), line.substring(colon + 1).trim()) != null && line.take(colon).lowercase() in setOf("content-length", "transfer-encoding")) throw Refusal(400, "a length twice")
            }
        }

        fun line(input: InputStream, most: Int): String {
            val out = StringBuilder()
            while (true) {
                val c = input.read()
                if (c < 0) throw EOFException("cut short")
                if (c == '\n'.code) return if (out.endsWith('\r')) out.substring(0, out.length - 1) else out.toString()
                if (out.length >= most) throw Refusal(431, "a line too long")
                if (c == 0) throw Refusal(400, "a zero in a header")
                out.append(c.toChar())
            }
        }
    }
}

internal class Request(val method: String, val path: String, val query: Map<String, String>, val head: Head) {
    companion object {
        fun read(input: InputStream): Request {
            val head = Head.read(input)
            val parts = head.first.split(' ')
            if (parts.size != 3 || !parts[1].startsWith('/') || parts[2] !in setOf("HTTP/1.1", "HTTP/1.0")) throw Refusal(400, "not a request")
            val query = parts[1].substringAfter('?', "").split('&').filter { it.isNotEmpty() }
            if (query.size > 16) throw Refusal(400, "too many parameters")
            return Request(parts[0], parts[1].substringBefore('?'), query.associate { decode(it.substringBefore('=')) to decode(it.substringAfter('=', "")) }, head)
        }
    }
}

internal fun encode(text: String): String = buildString {
    for (b in text.toByteArray()) { val c = b.toInt() and 0xFF; if (c < 128 && (c.toChar().isLetterOrDigit() || c.toChar() in "-._~")) append(c.toChar()) else append("%%%02X".format(c)) }
}

private fun decode(text: String): String {
    val out = ByteArrayOutputStream()
    var at = 0
    while (at < text.length) {
        when (val c = text[at++]) {
            '+' -> out.write(' '.code)
            '%' -> { out.write(text.substring(at, minOf(at + 2, text.length)).takeIf { it.length == 2 && it.all { d -> d.digitToIntOrNull(16) != null } }?.toInt(16) ?: throw Refusal(400, "a broken escape")); at += 2 }
            else -> out.write(c.code)
        }
    }
    return out.toByteArray().toString(Charsets.UTF_8)
}

/** The body, and nothing after it. If the other side stops early that is an error, never a shorter file. */
internal class Body(private val input: InputStream, head: Head, reply: Boolean = false) : InputStream() {
    private val chunked = head.fields["transfer-encoding"]?.let { if (it.lowercase() != "chunked" || "content-length" in head.fields) throw Refusal(400, "an unknown encoding"); true } ?: false
    /** Null when it is not told beforehand. */
    val length: Long? = if (chunked) null else head.fields["content-length"]?.let { text -> text.takeIf { it.length in 1..18 && it.all { c -> c in '0'..'9' } }?.toLong() ?: throw Refusal(400, "the length") } ?: if (reply) null else 0L
    private val open = length == null && !chunked
    private var left = length ?: 0L
    private var over = false
    private var begun = false

    override fun read(): Int { val one = ByteArray(1); return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF }

    override fun read(to: ByteArray, from: Int, count: Int): Int {
        if (count == 0) return 0
        if (open) return input.read(to, from, count)
        if (chunked && left == 0L && !over) next()
        if (left == 0L) return -1
        val n = input.read(to, from, minOf(left, count.toLong()).toInt())
        if (n < 0) throw EOFException("the body is cut short")
        left -= n
        return n
    }

    private fun next() {
        if (begun && Head.line(input, 2).isNotEmpty()) throw Refusal(400, "a broken chunk")
        begun = true
        val size = Head.line(input, 256).substringBefore(';').trim()
        left = size.takeIf { it.length in 1..15 && it.all { c -> c.digitToIntOrNull(16) != null } }?.toLong(16) ?: throw Refusal(400, "a broken chunk")
        if (left == 0L) { over = true; var lines = 0; while (Head.line(input, 1024).isNotEmpty()) if (++lines > 16) throw Refusal(400, "too many trailers") }
    }

    fun text(most: Int): String {
        if ((length ?: 0) > most) throw Refusal(413, "too long")
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val n = read(buffer)
            if (n < 0) return out.toByteArray().toString(Charsets.UTF_8)
            if (out.size() + n > most) throw Refusal(413, "too long")
            out.write(buffer, 0, n)
        }
    }
}

private val words = mapOf(200 to "OK", 204 to "No Content", 400 to "Bad Request", 403 to "Forbidden", 404 to "Not Found", 405 to "Method Not Allowed", 409 to "Conflict", 413 to "Content Too Large",
    422 to "Unprocessable Content", 429 to "Too Many Requests", 431 to "Request Header Fields Too Large", 500 to "Internal Server Error")

internal fun reply(out: OutputStream, code: Int, json: Any? = null) {
    val body = json?.let { Json.write(it).toByteArray() } ?: ByteArray(0)
    val type = if (body.isEmpty()) "" else "Content-Type: application/json\r\n"
    val length = if (code == 204) "" else "Content-Length: ${body.size}\r\n"
    out.write("HTTP/1.1 $code ${words[code] ?: "Error"}\r\n$type${length}Connection: close\r\n\r\n".toByteArray() + body)
    out.flush()
}

internal class Reply(val code: Int, val text: String) {
    companion object {
        fun read(input: InputStream, most: Int): Reply {
            val buffered = BufferedInputStream(input)
            repeat(5) {
                val head = Head.read(buffered)
                val parts = head.first.split(' ', limit = 3)
                val code = parts.getOrNull(1)?.takeIf { it.length == 3 && parts[0].startsWith("HTTP/1.") }?.toIntOrNull() ?: throw IOException("not an answer")
                if (code >= 200) return Reply(code, if (code == 204) "" else Body(buffered, head, reply = true).text(most))
            }
            throw IOException("no answer")
        }
    }
}
