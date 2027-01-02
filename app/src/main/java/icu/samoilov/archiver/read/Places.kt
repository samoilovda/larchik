package icu.samoilov.archiver.read

internal data class Place(val part: Int = 0, val fraction: Float = 0f) {
    val saved get() = (part.toLong() shl 32) or fraction.toRawBits().toLong()

    fun near(other: Place) = part == other.part && kotlin.math.abs(fraction - other.fraction) < 0.005f

    fun scrolled(y: Int, limit: Int, drawn: Boolean = false) = when {
        limit > 0 -> Place(part, (y.toFloat() / limit).coerceIn(0f, 1f))
        drawn -> Place(part, 1f)
        else -> this
    }

    companion object {
        fun restore(value: Long, count: Int): Place {
            val part = (value shr 32).toInt()
            val fraction = Float.fromBits(value.toInt())
            return if (part in 0 until count && fraction in 0f..1f) Place(part, fraction) else Place()
        }
    }
}

internal class Outline(parts: List<Part>, chapters: List<Chapter>, check: () -> Unit) {
    private val starts = LongArray(parts.size + 1)
    private val numbers = HashMap<String, Int>()
    private val entries = HashMap<String, Int>()

    init {
        parts.forEachIndexed { i, part ->
            check()
            starts[i + 1] = starts[i] + part.size.coerceAtLeast(1)
            numbers[part.address] = i
        }
        chapters.forEachIndexed { i, chapter ->
            check()
            entries.putIfAbsent(chapter.address.substringBefore('#'), i)
            entries[chapter.address] = i
        }
    }

    fun part(address: String) = numbers[address.substringBefore('#')]
    fun chapter(address: String) = entries[address] ?: entries[address.substringBefore('#')] ?: 0
    fun percent(place: Place): Int {
        val i = place.part
        val read = starts[i] + (starts[i + 1] - starts[i]) * place.fraction.toDouble()
        return (100 * read / starts.last()).toInt()
    }
}

internal class Matches(private val hits: List<Hit>, check: () -> Unit) {
    private val ends = IntArray(hits.size)
    val count: Int get() = ends.lastOrNull() ?: 0

    init {
        var total = 0
        hits.forEachIndexed { i, hit -> check(); total += hit.count; ends[i] = total }
    }

    fun at(index: Int): Pair<String, Int>? {
        if (count == 0) return null
        val number = index.mod(count)
        val i = ends.binarySearch(number + 1).let { if (it < 0) -it - 1 else it }
        return hits[i].address to (number + hits[i].count - ends[i])
    }
}
