package icu.samoilov.archiver

import icu.samoilov.archiver.Diff.Kind
import org.junit.Assert.*
import org.junit.Test
import kotlin.random.Random

class DiffTest {
    private fun rows(old: String, new: String, loose: Boolean = false) =
        Diff.lines(old.lines().map { Diff.Line(it, loose = loose) }, new.lines().map { Diff.Line(it, loose = loose) })
    private fun told(rows: List<Diff.Row>) = rows.joinToString("") { when (it.kind) { Kind.Same -> "="; Kind.Gone -> "-"; Kind.New -> "+"; Kind.Changed -> "~" } }

    @Test fun `lines that came, went and changed`() {
        assertEquals("=", told(rows("one", "one")))
        assertEquals("=-=", told(rows("a\nb\nc", "a\nc")))
        assertEquals("=+=", told(rows("a\nc", "a\nb\nc")))
        assertEquals("=~=", told(rows("a\nthe price is 100 euro\nc", "a\nthe price is 120 euro\nc")))
        assertEquals("=-+=", told(rows("a\nwhite horses run\nc", "a\nnothing in common here\nc")))
        assertEquals("only what is at the end of a line", "=", told(rows("a  ", "a")))
        assertEquals("an indent counts in a text", "~", told(rows("  a = 1", "a = 1")))
        assertEquals("and not in a document", "=", told(rows("  a\u00A0= 1", "a  = 1", loose = true)))
    }

    @Test fun `words in a changed line`() {
        fun told(old: String, new: String) = Diff.words(old, new).joinToString("") { when (it.kind) { Kind.Gone -> "[-${it.text}]"; Kind.New -> "[+${it.text}]"; else -> it.text } }
        assertEquals("Срок — [-десять][+пятнадцать] дней", told("Срок — десять дней", "Срок — пятнадцать дней"))
        assertEquals("[-старая цена][+другой срок], точка", told("старая цена, точка", "другой срок, точка"))
        assertEquals("a [+b ]c", told("a c", "a b c"))
        assertEquals("[+a]", told("", "a"))
        assertEquals("", told("", ""))
    }

    /** What is called the same must be the same, and both texts must come out whole and in order. */
    @Test fun `nothing is lost whatever the texts are`() {
        val random = Random(7)
        repeat(4000) { round ->
            val words = if (round % 2 == 0) 3 else 40
            val old = List(random.nextInt(30)) { random.nextInt(words) }
            val new = if (round % 3 == 0) List(random.nextInt(30)) { random.nextInt(words) }
                else old.flatMap { if (random.nextInt(5) == 0) emptyList() else if (random.nextInt(5) == 0) listOf(it, random.nextInt(words)) else listOf(it) }
            val rows = Diff.lines(old.map { Diff.Line("line $it") }, new.map { Diff.Line("line $it") })
            assertEquals(old.map { "line $it" }, rows.mapNotNull { it.old?.text })
            assertEquals(new.map { "line $it" }, rows.mapNotNull { it.new?.text })
            for (row in rows) assertEquals(row.kind == Kind.Same, row.old != null && row.old?.text == row.new?.text)
            val pieces = Diff.words(old.joinToString(" "), new.joinToString(" "))
            assertEquals(old.joinToString(" "), pieces.filter { it.kind != Kind.New }.joinToString("") { it.text })
            assertEquals(new.joinToString(" "), pieces.filter { it.kind != Kind.Gone }.joinToString("") { it.text })
            // No longer way than the best one, found the slow way.
            val a = old.toIntArray(); val b = new.toIntArray()
            val best = Array(a.size + 1) { IntArray(b.size + 1) }
            for (i in a.indices.reversed()) for (j in b.indices.reversed()) best[i][j] = if (a[i] == b[j]) best[i + 1][j + 1] + 1 else maxOf(best[i + 1][j], best[i][j + 1])
            assertEquals(best[0][0], Diff.match(a, b) {}.count { it >= 0 })
        }
    }

    @Test fun `long texts far from each other`() {
        val random = Random(1)
        val old = List(100_000) { "line $it of ${random.nextInt(1000)}" }
        val new = old.mapIndexedNotNull { i, line -> if (i % 50 == 0) null else if (i % 31 == 0) "$line, and more" else line }
        val start = System.nanoTime()
        val rows = Diff.lines(old.map { Diff.Line(it) }, new.map { Diff.Line(it) })
        assertEquals(old, rows.mapNotNull { it.old?.text }); assertEquals(new, rows.mapNotNull { it.new?.text })
        assertEquals(old.indices.count { it % 50 == 0 }, rows.count { it.kind == Kind.Gone })
        assertEquals(old.indices.count { it % 50 != 0 && it % 31 == 0 }, rows.count { it.kind == Kind.Changed })
        val other = List(50_000) { "${random.nextInt()} ${random.nextInt()}" }
        Diff.lines(old.map { Diff.Line(it) }, other.map { Diff.Line(it) })
        Diff.lines(List(50_000) { Diff.Line("${it % 2}") }, List(50_000) { Diff.Line("${it % 3}") })
        assertTrue("${(System.nanoTime() - start) / 1_000_000} ms", System.nanoTime() - start < 30_000_000_000)
    }
}
