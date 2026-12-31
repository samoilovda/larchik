package icu.samoilov.archiver.engine

/**
 * Guesses what an archive's names are written in. Every encoding turns the bytes into
 * some text; the right one turns them into text that looks like a language. How often
 * each letter turns up in a language comes from `names.models` (tools/make_models.py).
 */
object NameDetector {
    private const val RAW_BASE = 0x2800 // what our 7-Zip patch adds to a byte that is not plain ASCII
    private const val MAX_BYTES = 8192

    // Costs are natural logarithms times two: a difference of 14 is a thousand to one.
    private const val SYMBOL = 14
    private const val STRANGE_LETTER = 30
    private const val STRANGE = 36
    private const val BROKEN = 60
    /** Free only where an encoding makes the byte a part of a bigger character. */
    private const val ASCII = 6
    private const val ALL_CAPITALS = 3
    private const val BAD_CASE = 8
    private const val MIXED_ALPHABETS = 11
    private const val LONE_LATIN = 5
    private const val FOREIGN_LANGUAGE = 6
    private const val RARE_ENCODING = 8
    /** One name may be in another language than the rest, French among German ones. */
    private const val OTHER_LANGUAGE = 8
    /** Bytes that happen to be valid UTF-8 are rarely an accident, and less so the more there are. */
    private const val UTF8_EVIDENCE = 12

    private const val SYMBOLS = "№«»—–°§·•…“”‘’„"
    private const val CJK_SYMBOLS = "【】（）、。・「」『』《》〈〉～！？：；，－＿＆＋　々ー"

    private class Language(val code: String, val encodings: List<NameEncoding>, val costs: Map<Char, Int>) {
        val cjk = code.startsWith("zh") || code == "ja" || code == "ko"
        val latin = encodings.any { it.name.startsWith("Western") || it.name.startsWith("Central") || it.name.startsWith("Turkish") || it.name.startsWith("Baltic") }
    }

    private val languages: List<Language> by lazy {
        val byCharset = NameEncoding.entries.associateBy { it.charsetName }
        NameDetector::class.java.getResourceAsStream("/names.models")!!.bufferedReader().useLines { lines ->
            lines.map { line ->
                val (code, encodings, groups) = line.split('\t')
                val costs = HashMap<Char, Int>()
                for (group in groups.split(' ')) {
                    val cost = group.substringBefore(':').toInt()
                    group.substringAfter(':').forEach { costs[it] = cost }
                }
                Language(code, encodings.split(' ').map(byCharset::getValue).filter { it.charset != null }, costs)
            }.toList()
        }
    }

    fun isRaw(name: String) = name.any { it.code in RAW_BASE..RAW_BASE + 0xFF }

    /**
     * @param names as listed with raw bytes. Names the archive declared are among them and look ordinary.
     * @param preferred languages of the phone, like "ru" or "zh-Hant": they win when the bytes leave a doubt.
     * @return null when there is nothing to choose.
     */
    fun detect(names: List<String>, preferred: List<String> = emptyList()): NameEncoding? {
        var left = MAX_BYTES
        // The same folder in every path says nothing new.
        val parts = names.asSequence().mapNotNull(::storedBytes).flatMap(::split).map(::Name).distinct()
            .takeWhile { left -= it.bytes.size; left > 0 }.map { it.bytes }.toList()
        if (parts.isEmpty()) return null
        val utf8 = parts.all { NameEncoding.Utf8.decode(it) != null }
        // One stray name must not decide for the others, nor they for it: what is valid UTF-8 may be an accident.
        val telling = if (utf8) parts else parts.filter { NameEncoding.Utf8.decode(it) == null }

        return NameEncoding.available.mapNotNull { encoding ->
            val speakers = languages.filter { encoding in it.encodings || utf8 && encoding == NameEncoding.Utf8 }
            if (speakers.isEmpty()) return@mapNotNull null
            val texts = telling.map { encoding.decode(it)!! }
            val costs = speakers.map { language -> IntArray(texts.size) { cost(texts[it], language) } }
            val cheapest = IntArray(texts.size) { i -> costs.minOf { it[i] } }
            val cost = speakers.indices.minOf { l ->
                (if (speakers[l].code in preferred) 0 else FOREIGN_LANGUAGE) +
                    texts.indices.sumOf { minOf(costs[l][it], cheapest[it] + OTHER_LANGUAGE) }
            }
            encoding to cost + when (encoding) {
                NameEncoding.CyrillicKoi -> RARE_ENCODING
                NameEncoding.Utf8 -> -UTF8_EVIDENCE * texts.sumOf { text -> text.count { it.code >= 0x80 } }
                else -> 0
            }
        }.minBy { it.second }.first
    }

    private fun cost(text: String, language: Language): Int {
        var sum = 0
        var i = 0
        while (i < text.length) {
            if (!text[i].isLetter()) {
                val c = text[i++]
                sum += when {
                    c.code < 0x80 -> ASCII
                    c == '\uFFFD' || c.code in 0x80..0x9F -> BROKEN
                    language.cjk && c in CJK_SYMBOLS -> SYMBOL
                    // «Name» and № 5 are fine, but nobody puts a sign inside a word or glues these to one.
                    c in SYMBOLS -> {
                        val before = text.getOrNull(i - 2)?.isLetter() == true
                        val after = text.getOrNull(i)?.isLetter() == true
                        if (c != '’' && before && after || c in "°§…•" && after) STRANGE else SYMBOL
                    }
                    else -> STRANGE
                }
                continue
            }
            val start = i
            while (i < text.length && text[i].isLetter()) i++
            sum += wordCost(text.substring(start, i), language)
        }
        return sum
    }

    private fun wordCost(word: String, language: Language): Int {
        var sum = 0
        var plain = 0
        for (c in word) sum += if (c.code < 0x80) { plain++; ASCII }
            else language.costs[c] ?: language.costs[c.lowercaseChar()] ?: if (language.cjk && c in CJK_SYMBOLS) SYMBOL else STRANGE_LETTER
        if (plain == word.length || language.cjk) return sum
        if (language.latin) { if (plain == 0) sum += LONE_LATIN * (word.length - 1) }
        else if (plain > 0) sum += MIXED_ALPHABETS
        val capitals = word.count(Char::isUpperCase)
        if (capitals == word.length && word.length > 1) sum += ALL_CAPITALS
        else sum += BAD_CASE * (1 until word.length).count { word[it].isUpperCase() && word[it - 1].isLowerCase() || word[it].isLowerCase() && it > 1 && word[it - 1].isUpperCase() }
        return sum
    }
    private class Name(val bytes: ByteArray) {
        override fun equals(other: Any?) = other is Name && bytes.contentEquals(other.bytes)
        override fun hashCode() = bytes.contentHashCode()
    }

    private fun storedBytes(name: String): ByteArray? {
        if (name.none { it.code in RAW_BASE + 0x80..RAW_BASE + 0xFF }) return null
        // Mixed with other letters it is a name the archive declared, with real braille in it.
        if (name.any { it.code >= 0x80 && it.code !in RAW_BASE..RAW_BASE + 0xFF }) return null
        return bytes(name)
    }

    /** The other way round, for text that is not a name. */
    fun raw(bytes: ByteArray) = String(CharArray(bytes.size) { i -> bytes[i].toInt().and(0xFF).let { if (it < 0x80) it else it + RAW_BASE }.toChar() })

    /** The bytes behind a name listed raw. */
    fun bytes(name: String) = ByteArray(name.length) { i -> name[i].code.let { if (it < 0x80) it else it - RAW_BASE }.toByte() }

    /** The raw names that tell the most about their encoding, those with the most letters to guess. Each from a folder of its own while there are any. */
    fun samples(names: List<String>, most: Int = SAMPLES): List<String> {
        val telling = names.asSequence().map { it.trimEnd('/') }.filter { isRaw(it.substringAfterLast('/')) }.distinct()
            .map { path -> path to path.substringAfterLast('/').take(40).filter { it.code >= RAW_BASE + 0x80 }.toSet().size }.sortedByDescending { it.second }.map { it.first }.toList()
        val folders = HashSet<String>()
        val (first, rest) = telling.partition { folders.add(it.substringBeforeLast('/', "")) }
        return (first + rest).asSequence().map { it.substringAfterLast('/') }.distinct().take(most).toList()
    }
    private const val SAMPLES = 3

    private fun split(bytes: ByteArray): List<ByteArray> {
        val parts = mutableListOf<ByteArray>()
        var start = 0
        for (i in 0..bytes.size) if (i == bytes.size || bytes[i] == '/'.code.toByte()) {
            val part = bytes.copyOfRange(start, i)
            if (part.any { it < 0 }) parts += part
            start = i + 1
        }
        return parts
    }
}
