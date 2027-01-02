package icu.samoilov.archiver

import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom
import java.text.Normalizer
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Files in one web page that asks for a password and opens by itself, in any browser, without a network.
 *
 * After the page comes the data in base64: salt (16), counter (16), passes (4, big-endian), HMAC (32), then the files.
 * Files: name length (4), name, size (8), data, one after another, in AES-256-CTR.
 * master = PBKDF2-HMAC-SHA256(password in NFC, salt, passes), key = HMAC(master, "larchik-capsule/1/key"),
 * proof = HMAC(master, "larchik-capsule/1/mac"), and the HMAC is made with it of salt, counter, passes and what is encrypted.
 * The same is done backwards in assets/capsule.html.
 */
internal object Capsule {
    /** All of it has to fit into the memory of a browser, a few times over. */
    const val MOST = 40_000_000L
    private const val PASSES = 600_000

    fun write(files: List<File>, password: String, page: String, target: File, passes: Int = PASSES, random: SecureRandom = SecureRandom(), progress: (Int) -> Unit) {
        val salt = ByteArray(16).also(random::nextBytes)
        val counter = ByteArray(16).also(random::nextBytes)
        val master = master(Normalizer.normalize(password, Normalizer.Form.NFC).toByteArray(), salt, passes)
        val count = int(passes)
        val cipher = Cipher.getInstance("AES/CTR/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(hmac(master, "larchik-capsule/1/key".toByteArray()), "AES"), IvParameterSpec(counter)) }
        val proof = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(hmac(master, "larchik-capsule/1/mac".toByteArray()), "HmacSHA256")); update(salt); update(counter); update(count) }
        val total = files.sumOf { it.length() }.coerceAtLeast(1)
        // The proof stands before what it proves, so the files are sealed first.
        val sealed = target.resolveSibling(target.name + ".sealed")
        try {
            var done = 0L
            sealed.outputStream().buffered().use { out ->
                fun put(data: ByteArray, size: Int = data.size) { cipher.update(data, 0, size)?.let { proof.update(it); out.write(it) } }
                val buffer = ByteArray(65536)
                for (file in files) {
                    val stamp = file.stamp()
                    val name = file.name.toByteArray()
                    val size = file.length()
                    put(int(name.size)); put(name); put(int((size ushr 32).toInt())); put(int(size.toInt()))
                    var left = size
                    file.inputStream().use { input ->
                        while (left > 0) {
                            val n = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                            if (n < 0) throw icu.samoilov.archiver.engine.SourceChanged(file)
                            put(buffer, n); left -= n; done += n
                            progress((done * 90 / total).toInt())
                        }
                    }
                    if (file.stamp() != stamp) throw icu.samoilov.archiver.engine.SourceChanged(file)
                }
                cipher.doFinal()?.let { if (it.isNotEmpty()) { proof.update(it); out.write(it) } }
            }
            val (before, after) = page.split(PLACE).also { check(it.size == 2) }
            target.outputStream().buffered().use { out ->
                out.write(before.toByteArray())
                encode(listOf((salt + counter + count + proof.doFinal()).inputStream(), sealed.inputStream()), out)
                out.write(after.toByteArray())
            }
        } finally { sealed.delete() }
    }

    private fun encode(parts: List<InputStream>, out: OutputStream) {
        // Closing the encoder writes its last letters, and would close the file with them.
        val open = object : java.io.FilterOutputStream(out) { override fun close() = flush(); override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len) }
        Base64.getEncoder().wrap(open).use { to -> parts.forEach { part -> part.use { it.copyTo(to) } } }
    }

    private fun int(n: Int) = byteArrayOf((n ushr 24).toByte(), (n ushr 16).toByte(), (n ushr 8).toByte(), n.toByte())
    private fun hmac(key: ByteArray, data: ByteArray) = Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); doFinal(data) }

    /** PBKDF2 by hand: what Java takes for the bytes of a password differs from one Android to another. */
    internal fun master(password: ByteArray, salt: ByteArray, passes: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(password, "HmacSHA256")) }
        mac.update(salt)
        var last = mac.doFinal(int(1))
        val all = last.copyOf()
        repeat(passes - 1) {
            last = mac.doFinal(last)
            for (i in all.indices) all[i] = (all[i].toInt() xor last[i].toInt()).toByte()
        }
        return all
    }

    const val PLACE = "@DATA@"
}
