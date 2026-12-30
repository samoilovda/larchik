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
            assertEquals(letter.lines(), text.lines)
        }
    }

    @Test fun textsThatSayWhatTheyAreIn() {
        val marked = listOf(
            letter.toByteArray(), byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + letter.toByteArray(),
            byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + letter.toByteArray(Charsets.UTF_16LE), byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + letter.toByteArray(Charsets.UTF_16BE),
        )
        for (bytes in marked) Preview.text(bytes, listOf("ru")).let { assertEquals(letter.lines(), it.lines); assertNull(it.encoding) }
        assertEquals(listOf(""), Preview.text(ByteArray(0), emptyList()).lines)
    }

    @Test fun chosenByHand() = assertEquals(letter.lines(), Preview.text(letter.toByteArray(NameEncoding.CyrillicDos.charset!!), emptyList(), NameEncoding.CyrillicDos).lines)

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

    @Test fun hides() {
        assertTrue(FileActions.visible("a", false)); assertFalse(FileActions.visible(".a", false)); assertTrue(FileActions.visible(".a", true))
        assertFalse(FileActions.visible(Trash.FOLDER, true)); assertFalse(FileActions.visible(".larchik-1.part", true))
    }
}
