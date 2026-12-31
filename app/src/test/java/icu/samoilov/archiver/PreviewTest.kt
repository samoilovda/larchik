package icu.samoilov.archiver

import icu.samoilov.archiver.engine.NameEncoding
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PreviewTest {
    private val letter = "Здравствуйте!\nПосылаю смету и договор, посмотрите до пятницы.\n\nС уважением, Юлия"

    @Test fun oldTexts() {
        for (stored in listOf(NameEncoding.CyrillicWindows, NameEncoding.CyrillicDos)) {
            val text = Preview.text(letter.toByteArray(stored.charset!!), listOf("ru"))
            assertEquals(stored, text.encoding)
            assertEquals(stored.charsetName, text.charset)
            assertEquals(letter.lines(), text.lines)
        }
    }

    @Test fun tablesInFrames() {
        val table = "╔" + "═".repeat(60) + "╗\r\n║ Привет из прошлого века" + " ".repeat(20) + "║\r\n" + "░▒▓█".repeat(9) + "\r\n╠" + "═".repeat(20) + "╬" + "═".repeat(39) + "╣\r\n║ Цена │ Имя ║\r\n╚" + "═".repeat(60) + "╝"
        val text = Preview.text(table.toByteArray(NameEncoding.CyrillicDos.charset!!), listOf("ru"))
        assertEquals(NameEncoding.CyrillicDos, text.encoding); assertEquals(table, text.whole)
    }

    @Test fun textsThatSayWhatTheyAreIn() {
        val marked = listOf(
            letter.toByteArray(), byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + letter.toByteArray(),
            byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + letter.toByteArray(Charsets.UTF_16LE), byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + letter.toByteArray(Charsets.UTF_16BE),
        )
        assertEquals(listOf("UTF-8", "UTF-8", "UTF-16 LE", "UTF-16 BE"), marked.map { Preview.text(it, listOf("ru")).charset })
        for (bytes in marked) Preview.text(bytes, listOf("ru")).let { assertEquals(letter.lines(), it.lines); assertNull(it.encoding) }
        assertEquals(listOf(""), Preview.text(ByteArray(0), emptyList()).lines)
    }

    @Test fun chosenByHand() = assertEquals(letter.lines(), Preview.text(letter.toByteArray(NameEncoding.CyrillicDos.charset!!), emptyList(), NameEncoding.CyrillicDos).lines)

    @Test fun endsOfALongText() {
        val file = java.io.File.createTempFile("long", ".log")
        try {
            val lines = List(100) { "строка номер $it" }
            for (charset in listOf(Charsets.UTF_8, NameEncoding.CyrillicDos.charset!!)) {
                file.writeText(lines.joinToString("\n"), charset)
                val start = String(Preview.bytes(file, false, 501), charset).trimEnd('\n').lines(); val end = String(Preview.bytes(file, true, 501), charset).lines()
                assertTrue(start.size in 5..40); assertEquals(lines.take(start.size), start)
                assertTrue(end.size in 5..40); assertEquals(lines.takeLast(end.size), end)
            }
            // One line, and the cut falls into the middle of a letter.
            file.writeText("ж".repeat(1000))
            for (end in listOf(false, true)) for (most in 501..504) Preview.bytes(file, end, most).let { assertTrue(it.size in most - 5..most); assertFalse('\uFFFD' in String(it)) }
            file.writeBytes(byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + "ж\n".repeat(1000).toByteArray(Charsets.UTF_16LE))
            for (end in listOf(false, true)) for (most in 501..502) assertTrue(Preview.text(Preview.bytes(file, end, most), emptyList()).lines.all { it == "ж" || it.isEmpty() })
            assertEquals(file.length().toInt(), Preview.bytes(file).size)
        } finally { file.delete() }
    }

    @Test fun savedInUtf8() {
        val old = Preview.text(letter.toByteArray(NameEncoding.CyrillicWindows.charset!!), listOf("ru"))
        assertTrue(old.old); assertFalse(old.broken); assertEquals(letter, String(Preview.toUtf8("a.txt", old.whole)))
        assertFalse(Preview.text(letter.toByteArray(), listOf("ru")).old); assertTrue(Preview.text(byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x36, 4), emptyList()).old)
        assertEquals("<?xml version=\"1.0\" encoding=\"UTF-8\"?><a/>", String(Preview.toUtf8("a.XML", "<?xml version=\"1.0\" encoding=\"windows-1251\"?><a/>")))
        assertEquals(0xEF.toByte(), Preview.toUtf8("a.csv", "1")[0])
    }

    @Test fun longLinesAreCut() = Preview.text("a".repeat(4500).toByteArray(), emptyList()).let { assertEquals(listOf(2000, 2000, 500), it.rows.map(String::length)); assertEquals(4500, it.whole.length) }

    @Test fun kinds() {
        assertTrue(Preview.isPicture("a/B.JPG")); assertTrue(Preview.isText("docs/README")); assertFalse(Preview.isText("a.txt/b.exe"))
        assertTrue(Preview.hasColumns("a/B.CSV")); assertFalse(Preview.hasColumns("a.txt"))
    }

    @Test fun numbersInNames() = assertEquals(
        listOf("a", "IMG_1.jpg", "img_2.jpg", "IMG_002b.jpg", "IMG_10.jpg", "Глава 9", "Глава 11"),
        listOf("Глава 11", "IMG_10.jpg", "IMG_002b.jpg", "a", "img_2.jpg", "Глава 9", "IMG_1.jpg").sortedWith(Storage.natural),
    )
}

class FileActionsTest {
    @Test fun finds() {
        val names = listOf("Договор аренды.pdf", "IMG_2026_01.jpg", "a+b (1).txt", "notes.PDF")
        fun found(wanted: String) = names.filter(FileActions.matcher(wanted))
        assertEquals(listOf(names[0]), found("договор")); assertEquals(listOf(names[1]), found("2026")); assertEquals(listOf(names[0], names[3]), found("*.pdf"))
        assertEquals(listOf(names[1]), found("img_????_*")); assertEquals(listOf(names[2]), found("a+b (1)*")); assertEquals(listOf(names[2]), found("+b (")); assertEquals(emptyList<String>(), found("img?.jpg"))
    }

    @Test fun sumsInAText() {
        val sha = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        FileActions.sumIn("$sha  file.apk\n")!!.let { assertEquals("SHA-256", it.algorithm); assertEquals(sha, it.value) }
        assertEquals("MD5", FileActions.sumIn("MD5: D41D8CD98F00B204E9800998ECF8427E")!!.algorithm); assertEquals("SHA-1", FileActions.sumIn(sha.take(40))!!.algorithm)
        for (text in listOf("", "hello", sha.take(39), sha + "0", "x$sha")) assertEquals(text, null, FileActions.sumIn(text))
    }

    @Test fun hides() {
        assertTrue(FileActions.visible("a", false)); assertFalse(FileActions.visible(".a", false)); assertTrue(FileActions.visible(".a", true))
        assertFalse(FileActions.visible(Trash.FOLDER, true)); assertFalse(FileActions.visible(".larchik-1.part", true))
    }
}
