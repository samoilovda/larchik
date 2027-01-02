package icu.samoilov.archiver

/** What has changed between two texts: first by lines, then by words in the lines that were changed. */
internal object Diff {
    /** @property where the number of the line, or the sheet and the row. @property loose indents mean nothing, as in a document */
    class Line(val text: String, val where: String = "", val loose: Boolean = false) {
        val key = if (loose) spaces.replace(text, " ").trim() else text.trimEnd()
    }

    enum class Kind { Same, Gone, New, Changed }
    /** @property kind Gone is only in the old text, New only in the new one */
    class Piece(val kind: Kind, val text: String)
    class Row(val kind: Kind, val old: Line?, val new: Line?) {
        /** Cut for the screen: one line of a megabyte would stop it. */
        var parts: List<List<Piece>> = emptyList(); private set
        val pieces get() = parts.flatten()

        internal fun cut(check: () -> Unit) = also {
            val whole = if (kind == Kind.Changed) words(old!!.text, new!!.text, !old.loose && !new.loose, check) else listOf(Piece(kind, (new ?: old)!!.text))
            parts = if (whole.sumOf { it.text.length } <= WIDE) listOf(whole) else buildList {
                var part = mutableListOf<Piece>()
                var left = WIDE
                for (piece in whole) {
                    var from = 0
                    while (from < piece.text.length) {
                        val to = minOf(piece.text.length, from + left)
                        part += Piece(piece.kind, piece.text.substring(from, to))
                        left -= to - from
                        from = to
                        if (left == 0) { add(part); part = mutableListOf(); left = WIDE; check() }
                    }
                }
                if (part.isNotEmpty()) add(part)
            }
        }
        internal fun turned() = Row(when (kind) { Kind.Gone -> Kind.New; Kind.New -> Kind.Gone; else -> kind }, new, old)
    }

    private val spaces = Regex("[\\s\\u00A0\\u2007\\u202F]+")
    private fun Char.blank() = isWhitespace() || this == '\u00A0' || this == '\u2007' || this == '\u202F'
    private fun Char.inWord() = isLetterOrDigit() || isSurrogate() || category == CharCategory.NON_SPACING_MARK || category == CharCategory.COMBINING_SPACING_MARK
    /** Words, runs of spaces, and every other sign by itself. */
    private fun tokens(text: String, check: () -> Unit = {}): List<String> = buildList {
        var i = 0
        while (i < text.length) {
            if (size % 4096 == 0) check()
            val from = i++
            if (text[from].inWord()) while (i < text.length && text[i].inWord()) i++
            else if (text[from].blank()) while (i < text.length && text[i].blank()) i++
            add(text.substring(from, i))
        }
    }
    /** Past this many differences in a row the shortest way is not worth its memory. */
    private const val FAR = 400
    private const val WIDE = 2000
    /** So much of a line tells whether two are alike. */
    private const val ENOUGH = 20_000

    fun lines(old: List<Line>, new: List<Line>, check: () -> Unit = {}): List<Row> {
        val ids = HashMap<String, Int>()
        val a = IntArray(old.size) { ids.getOrPut(old[it].key) { ids.size } }
        val b = IntArray(new.size) { ids.getOrPut(new[it].key) { ids.size } }
        val match = match(a, b, check)
        val rows = ArrayList<Row>(maxOf(a.size, b.size))
        var i = 0
        var j = 0
        while (i < a.size || j < b.size) {
            check()
            if (i < a.size && match[i] == j) { rows += Row(Kind.Same, old[i++], new[j++]); continue }
            val fromOld = i
            val fromNew = j
            while (i < a.size && match[i] < 0) i++
            j = if (i < a.size) match[i] else b.size
            changed(old.subList(fromOld, i), new.subList(fromNew, j), rows, check)
        }
        rows.forEach { check(); it.cut(check) }
        return rows
    }

    fun turned(rows: List<Row>, check: () -> Unit = {}) = rows.map { check(); it.turned().cut(check) }

    /** In a place where both texts differ, the lines that are much the same stand as one changed line. */
    private fun changed(old: List<Line>, new: List<Line>, rows: MutableList<Row>, check: () -> Unit) {
        val pairs = IntArray(old.size) { -1 }
        if (old.isNotEmpty() && new.isNotEmpty()) {
            val a = old.map { bag(it.key) }
            val b = new.map { bag(it.key) }
            if (old.size.toLong() * new.size <= 10_000) {
                val best = Array(old.size + 1) { FloatArray(new.size + 1) }
                val like = Array(old.size) { i -> check(); FloatArray(new.size) { j -> like(a[i], b[j]) } }
                for (i in old.indices.reversed()) for (j in new.indices.reversed())
                    best[i][j] = maxOf(best[i + 1][j], best[i][j + 1], if (like[i][j] > 0) best[i + 1][j + 1] + like[i][j] else 0f)
                var i = 0
                var j = 0
                while (i < old.size && j < new.size) when {
                    like[i][j] > 0 && best[i][j] == best[i + 1][j + 1] + like[i][j] -> pairs[i++] = j++
                    best[i][j] == best[i + 1][j] -> i++
                    else -> j++
                }
            } else {
                var next = 0
                for (i in old.indices) {
                    check()
                    val at = (next until minOf(next + 20, new.size)).firstOrNull { like(a[i], b[it]) > 0 } ?: continue
                    pairs[i] = at
                    next = at + 1
                }
            }
        }
        var i = 0
        var j = 0
        while (i < old.size || j < new.size) {
            val from = i
            while (i < old.size && pairs[i] < 0) i++
            for (at in from until i) rows += Row(Kind.Gone, old[at], null)
            val to = if (i < old.size) pairs[i] else new.size
            while (j < to) rows += Row(Kind.New, null, new[j++])
            if (i < old.size) rows += Row(Kind.Changed, old[i++], new[j++])
        }
    }

    private fun bag(text: String): Map<String, Int> = HashMap<String, Int>().also { bag ->
        for (word in tokens(text.take(ENOUGH))) if (word[0].inWord()) bag.merge(word.lowercase(), 1, Int::plus)
    }

    /** How much of the words is in both, 0 when it is too little to call it the same line. */
    private fun like(a: Map<String, Int>, b: Map<String, Int>): Float {
        val all = a.values.sum() + b.values.sum()
        if (all == 0) return .5f
        val both = a.entries.sumOf { (word, count) -> minOf(count, b[word] ?: 0) }
        return (2f * both / all).takeIf { it >= .4f } ?: 0f
    }

    /** @param exact one space and two are not the same */
    fun words(old: String, new: String, exact: Boolean = false, check: () -> Unit = {}): List<Piece> {
        val a = tokens(old, check)
        val b = tokens(new, check)
        val ids = HashMap<String, Int>()
        fun id(word: String) = ids.getOrPut(if (!exact && word[0].blank()) " " else word) { ids.size }
        val match = match(IntArray(a.size) { id(a[it]) }, IntArray(b.size) { id(b[it]) }, check)
        // A lone space or comma between two changed words only breaks the line up.
        for (i in a.indices) if (match[i] >= 0 && !a[i][0].inWord()) {
            val j = match[i]
            val before = i > 0 && j > 0 && match[i - 1] != j - 1
            val after = i < a.lastIndex && j < b.lastIndex && match[i + 1] != j + 1
            if (before && after) match[i] = -1
        }
        val pieces = mutableListOf<Piece>()
        fun add(kind: Kind, words: List<String>) { if (words.isNotEmpty()) pieces += Piece(kind, words.joinToString("")) }
        var i = 0
        var j = 0
        while (i < a.size || j < b.size) {
            val from = i
            val start = j
            while (i < a.size && match[i] == j) { i++; j++ }
            add(Kind.Same, b.subList(start, j))
            val gone = i
            while (i < a.size && match[i] < 0) i++
            add(Kind.Gone, a.subList(gone, i))
            val to = if (i < a.size) match[i] else b.size
            add(Kind.New, b.subList(j, to))
            j = to
            check(i > from || j > start)
        }
        return pieces
    }

    /** For every one of [a] its place in [b], or -1. The places only grow. */
    fun match(a: IntArray, b: IntArray, check: () -> Unit): IntArray {
        val match = IntArray(a.size) { -1 }
        val left = ArrayDeque<IntArray>()
        left += intArrayOf(0, a.size, 0, b.size)
        while (left.isNotEmpty()) {
            check()
            var (i, iEnd, j, jEnd) = left.removeLast()
            while (i < iEnd && j < jEnd && a[i] == b[j]) match[i++] = j++
            while (i < iEnd && j < jEnd && a[iEnd - 1] == b[jEnd - 1]) match[--iEnd] = --jEnd
            if (i == iEnd || j == jEnd || shortest(a, i, iEnd, b, j, jEnd, match, check)) continue
            // Too different to go through step by step: what is there once in both texts holds the rest in place.
            val anchors = anchors(a, i, iEnd, b, j, jEnd)
            if (anchors.isEmpty()) continue
            for ((x, y) in anchors) {
                match[x] = y
                left += intArrayOf(i, x, j, y)
                i = x + 1
                j = y + 1
            }
            left += intArrayOf(i, iEnd, j, jEnd)
        }
        return match
    }

    /** The way of Myers with the fewest differences. False when there are more than [FAR]. */
    private fun shortest(a: IntArray, a0: Int, a1: Int, b: IntArray, b0: Int, b1: Int, match: IntArray, check: () -> Unit): Boolean {
        val n = a1 - a0
        val m = b1 - b0
        val most = minOf(n + m, FAR)
        val far = IntArray(2 * most + 3)
        val zero = most + 1
        val seen = ArrayList<IntArray>()
        for (d in 0..most) {
            check()
            seen += far.copyOfRange(zero - d - 1, zero + d + 2)
            for (k in -d..d step 2) {
                var x = if (k == -d || k != d && far[zero + k - 1] < far[zero + k + 1]) far[zero + k + 1] else far[zero + k - 1] + 1
                // Past the end of either there is nothing to go through.
                while (x < n && x - k < m && x - k >= 0 && a[a0 + x] == b[b0 + x - k]) x++
                far[zero + k] = x
                if (x < n || x - k < m) continue
                back(seen, d, n, m) { from, to, count -> for (at in 0 until count) match[a0 + from + at] = b0 + to + at }
                return true
            }
        }
        return false
    }

    private fun back(seen: List<IntArray>, last: Int, n: Int, m: Int, run: (Int, Int, Int) -> Unit) {
        var x = n
        var y = m
        for (d in last downTo 1) {
            val far = seen[d]
            val zero = d + 1
            val k = x - y
            val down = k == -d || k != d && far[zero + k - 1] < far[zero + k + 1]
            val before = if (down) k + 1 else k - 1
            val px = far[zero + before]
            val start = if (down) px else px + 1
            if (x > start) run(start, start - k, x - start)
            x = px
            y = px - before
        }
        if (x > 0) run(0, 0, x)
    }

    private fun anchors(a: IntArray, a0: Int, a1: Int, b: IntArray, b0: Int, b1: Int): List<Pair<Int, Int>> {
        fun once(all: IntArray, from: Int, to: Int) = HashMap<Int, Int>().also { for (i in from until to) it.merge(all[i], i) { _, _ -> -1 } }
        val there = once(b, b0, b1)
        val pairs = once(a, a0, a1).entries.filter { it.value >= 0 }.mapNotNull { (id, x) -> there[id]?.takeIf { it >= 0 }?.let { x to it } }.sortedBy { it.first }
        // The longest run of them that goes the same way in both.
        val ends = ArrayList<Int>()
        val before = IntArray(pairs.size) { -1 }
        for (i in pairs.indices) {
            val place = ends.binarySearch { pairs[it].second.compareTo(pairs[i].second) }.let { if (it >= 0) it else -it - 1 }
            if (place > 0) before[i] = ends[place - 1]
            if (place == ends.size) ends += i else ends[place] = i
        }
        return generateSequence(ends.lastOrNull()) { before[it].takeIf { it >= 0 } }.map(pairs::get).toList().asReversed()
    }
}
