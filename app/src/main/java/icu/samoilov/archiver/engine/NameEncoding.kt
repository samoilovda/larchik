package icu.samoilov.archiver.engine

import java.io.File
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/** Encodings for names an archive stores without saying what they are in. */
enum class NameEncoding(val charsetName: String, val label: String) {
    Utf8("UTF-8", "UTF-8"),
    CyrillicDos("IBM866", "Русская · DOS 866"),
    CyrillicWindows("windows-1251", "Русская · Windows 1251"),
    CyrillicKoi("KOI8-R", "Русская · KOI8-R"),
    ChineseSimplified("GB18030", "简体中文 · GBK"),
    ChineseTraditional("Big5", "繁體中文 · Big5"),
    Japanese("windows-31j", "日本語 · Shift JIS"),
    JapaneseEuc("EUC-JP", "日本語 · EUC-JP"),
    Korean("x-windows-949", "한국어 · CP949"),
    WesternDos("IBM850", "Western · DOS 850"),
    WesternWindows("windows-1252", "Western · Windows 1252"),
    CentralDos("IBM852", "Central European · DOS 852"),
    CentralWindows("windows-1250", "Central European · Windows 1250"),
    GreekDos("IBM737", "Ελληνικά · DOS 737"),
    GreekWindows("windows-1253", "Ελληνικά · Windows 1253"),
    TurkishDos("IBM857", "Türkçe · DOS 857"),
    TurkishWindows("windows-1254", "Türkçe · Windows 1254"),
    HebrewDos("IBM862", "עברית · DOS 862"),
    HebrewWindows("windows-1255", "עברית · Windows 1255"),
    ArabicWindows("windows-1256", "العربية · Windows 1256"),
    BalticDos("IBM775", "Baltic · DOS 775"),
    BalticWindows("windows-1257", "Baltic · Windows 1257"),
    Thai("x-windows-874", "ไทย · Windows 874"),
    Vietnamese("windows-1258", "Tiếng Việt · Windows 1258");

    val charset: Charset? by lazy { runCatching { Charset.forName(charsetName) }.getOrNull() }

    /** What one byte (0..255) or a pair (lead * 256 + trail) stands for, 0 for nothing. Made once, 128 KB. */
    val table: CharArray by lazy {
        val table = CharArray(0x10000)
        val charset = charset ?: return@lazy table
        val decoder = charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
        val out = CharBuffer.allocate(4)
        fun decode(vararg bytes: Byte): Char {
            out.clear()
            decoder.reset()
            val input = ByteBuffer.wrap(bytes)
            if (decoder.decode(input, out, true).isError || decoder.flush(out).isError) return '\u0000'
            // A pair that is really two characters, or one Java can only write as two, is not a pair for us.
            return if (out.position() == 1 && out[0] != '\uFFFD') out[0] else '\u0000'
        }
        for (b in 0..0xFF) table[b] = decode(b.toByte())
        if (this != Utf8 && charset.newEncoder().maxBytesPerChar() > 1f) {
            for (lead in 0x81..0xFE) if (table[lead] == '\u0000') {
                for (trail in 0x40..0xFE) table[(lead shl 8) + trail] = decode(lead.toByte(), trail.toByte())
            }
        }
        table
    }

    fun writeTable(file: File) {
        val bytes = ByteArray(table.size * 2)
        table.forEachIndexed { i, c -> bytes[i * 2] = c.code.toByte(); bytes[i * 2 + 1] = (c.code shr 8).toByte() }
        file.writeBytes(bytes)
    }

    /** Null where [bytes] do not spell a character. */
    fun decode(bytes: ByteArray): String? {
        if (this == Utf8) return try {
            Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: java.nio.charset.CharacterCodingException) { null }
        val text = StringBuilder()
        var i = 0
        while (i < bytes.size) {
            val b = bytes[i++].toInt() and 0xFF
            var c = if (b < 0x80) b.toChar() else table[b]
            if (c == '\u0000' && i < bytes.size) c = table[(b shl 8) + (bytes[i++].toInt() and 0xFF)]
            text.append(if (c == '\u0000') '\uFFFD' else c)
        }
        return text.toString()
    }

    /** What [sample] says in this encoding, see [Archive.samples]. */
    fun read(sample: String): String = decode(NameDetector.bytes(sample)).orEmpty().replace('\\', '/').trimEnd('/').substringAfterLast('/').ifEmpty { "\uFFFD" }

    companion object { val available by lazy { entries.filter { it.charset != null } } }
}
