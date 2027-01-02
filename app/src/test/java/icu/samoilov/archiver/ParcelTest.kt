package icu.samoilov.archiver

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.CRC32

class ParcelTest {
    @Test fun recipesComeBackAsTheyWere() {
        val all = listOf(Parcel("Банк", mark = "Копия, 01.01\tдля", shape = Parcel.Shape.Pdf, limit = 10_000_000), Parcel("a", false, 1600, "", Parcel.Shape.Seven, 0, true, true))
        assertEquals("Копия, 01.01для", Parcel.read(all[0].save())!!.mark)
        assertEquals(all[1], Parcel.read(all[1].save()))
        for (bad in listOf("", "x", all[1].save().replace("Seven", "Rar"), all[1].save().replace("1600", "-5"), Parcel().save())) assertNull(Parcel.read(bad))
        assertFalse("\n" in Parcel("a\nb").save())
    }

    @Test fun everyStepIsSmaller() {
        for (side in listOf(0, 2560, 1600)) {
            val ladder = Parcel.ladder(side)
            assertEquals(side to 85, ladder.first())
            ladder.drop(if (side == 0) 1 else 0).zipWithNext { a, b -> assertTrue(b.first < a.first && b.second < a.second) }
        }
    }

    private fun chunk(name: String, data: ByteArray = ByteArray(3)): ByteArray {
        val body = name.toByteArray() + data
        fun int(n: Int) = byteArrayOf((n ushr 24).toByte(), (n ushr 16).toByte(), (n ushr 8).toByte(), n.toByte())
        return int(data.size) + body + int(CRC32().apply { update(body) }.value.toInt())
    }
    private val mark = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 13, 10, 26, 10)
    private fun strip(data: ByteArray) = ByteArrayOutputStream().also { stripPng(data.inputStream(), it) {} }.toByteArray()

    @Test fun pngLosesOnlyWhatTells() {
        val before = mark + chunk("IHDR") + chunk("gAMA")
        val after = chunk("IDAT", ByteArray(100_000) { it.toByte() }) + chunk("IEND", ByteArray(0))
        val dirty = before + chunk("tEXt", "Author Denis".toByteArray()) + chunk("eXIf") + chunk("prVt") + chunk("iTXt") + chunk("tIME") + after + "a secret after the end".toByteArray()
        assertArrayEquals(before + after, strip(dirty))
        for (size in listOf(0, 7, 20, before.size + 50)) assertThrows(IOException::class.java) { strip((before + after).copyOf(size)) }
        assertThrows(IOException::class.java) { strip(mark + byteArrayOf(-1, -1, -1, -1) + "IDAT".toByteArray()) }
    }
}
