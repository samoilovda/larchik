package icu.samoilov.archiver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.LocalDateTime

class TrayTest {
    @get:Rule val folder = TemporaryFolder()
    private val now = 1_800_000_000_000L

    @Test fun twoDays() {
        val file = "/storage/emulated/0/Download/a.pdf"
        assertTrue(Storage.fresh(file, now - 47 * 3600_000L, now))
        assertFalse(Storage.fresh(file, now - 49 * 3600_000L, now))
        // A date from the future is a wrong clock, and would stay on top for ever.
        assertFalse(Storage.fresh(file, now + 3600_000L, now))
    }

    @Test fun whatIsNobodysBusiness() {
        for (path in listOf("/storage/emulated/0/.larchik-trash/a.pdf", "/storage/emulated/0/DCIM/.thumbnails/1.jpg", "/storage/emulated/0/Android/media/x/a.jpg".replace("media", "data"), "/storage/emulated/0/Download/.a"))
            assertFalse(path, Storage.fresh(path, now, now))
    }

    @Test fun foldersBeside() {
        for (name in listOf("b 10", "b 2", "a", ".hidden")) folder.newFolder(name)
        folder.newFile("file")
        val at = folder.root.resolve("b 2")
        assertEquals(listOf("a", "b 2", "b 10"), Storage.beside(at, false).map { it.name })
        assertEquals(4, Storage.beside(at, true).size)
        // The hidden one a person stands in is there even if the others are not shown.
        assertTrue(folder.root.resolve(".hidden") in Storage.beside(folder.root.resolve(".hidden"), false))
    }

    @Test fun namesOfWhatIsPasted() {
        val time = LocalDateTime.of(2027, 1, 2, 9, 5)
        assertEquals("Text 2027-01-02 09-05.txt", Clip.name("Text", null, time) { null })
        assertEquals("Picture 2027-01-02 09-05.jpg", Clip.name("Picture", "image/jpeg", time) { "jpg" })
        assertEquals("Picture 2027-01-02 09-05.png", Clip.name("Picture", "image/something", time) { null })
        assertTrue(Disk.allowed(Clip.name("Картинка", "image/png", time) { "png" }))
    }
}
