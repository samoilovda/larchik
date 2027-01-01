package icu.samoilov.archiver

import icu.samoilov.archiver.scan.SheetSize
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class LighterTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun scalesTheLongSideWithoutStretchingOrUpscaling() {
        val size = PhotoSize()
        assertEquals(SheetSize(1600, 1200), size.pixels(8192, 6144))
        assertEquals(SheetSize(1200, 1600), size.pixels(3012, 4016))
        assertEquals(SheetSize(1, 1600), size.pixels(1, Int.MAX_VALUE))
        assertEquals(SheetSize(16, 9), size.pixels(16, 9))
        assertEquals(SheetSize(2560, 1440), PhotoSize(2560).pixels(3840, 2160))
        assertEquals(SheetSize(8192, 6144), PhotoSize(0).pixels(8192, 6144))
        assertEquals(4, sampleSize(8192, 6144, 1600))
        assertEquals(2, sampleSize(6144, 8192, 2560))
        assertEquals(1, sampleSize(8192, 6144, 0))
        assertEquals(1, sampleSize(600, 800, 1600))
    }

    @Test fun transparentPixelsEvenInWebpChoosePng() {
        val webp = File("background.webp")
        val opaque = intArrayOf(-1, 0xff000000.toInt())
        assertEquals("background.jpg", photoName(webp, transparent(opaque)))
        for (alpha in listOf(0, 1, 127, 254))
            assertEquals("background.png", photoName(webp, transparent(opaque + (alpha shl 24))))
    }

    @Test fun decodingAndTurningMustFitBeforeAllocatingEitherBitmap() {
        val heap = 256L shl 20
        assertFalse(fitsPhoto(20000, 10000, 1, heap))
        assertFalse(fitsPhoto(20000, 10000, 1, 4096L shl 20))
        assertFalse(fitsPhoto(Int.MAX_VALUE, Int.MAX_VALUE, 1, heap))
        assertFalse(fitsPhoto(4000, 3000, 1, 128L shl 20))
        assertTrue(fitsPhoto(4000, 3000, 1, heap))
        assertTrue(fitsPhoto(20000, 10000, sampleSize(20000, 10000, 1600), heap))
    }

    @Test fun originalBytesCannotBringBackLocationOrRotation() {
        val keep = PhotoSize(remove = false)
        assertTrue(keep.original(true, false, 100, 101))
        assertFalse(keep.original(true, true, 100, 101))
        assertFalse(keep.original(false, false, 100, 101))
        assertFalse(keep.original(true, false, 100, 99))
        assertFalse(PhotoSize().original(true, false, 100, 101))
    }

    @Test fun newNamesFollowOutputFormatAndNeverReplaceAnotherCopy() {
        val names = listOf("1.jpg", "1.JPEG", "2.png", "3.WebP", "4.HEIC")
        assertTrue(names.all { canLighten(File(it)) })
        assertFalse(canLighten(File("a.gif")))
        assertEquals("a.b.jpg", photoName(File("sub/a.b.heic"), false))
        assertEquals("a.png", photoName(File("a.PNG"), true))
        val dir = temp.newFolder()
        val first = temp.newFile("${dir.name}/1.jpg")
        first.writeText("untouched")
        val second = Storage.free(dir, photoName(File("1.webp"), false))
        assertEquals("1 (2).jpg", second.name)
        assertTrue(second.createNewFile())
        assertEquals("1 (3).jpg", Storage.free(dir, photoName(File("1.jpeg"), false)).name)
        assertEquals("untouched", first.readText())
    }
}
