package icu.samoilov.archiver

import icu.samoilov.archiver.engine.sweep
import icu.samoilov.archiver.Xray.Inside
import icu.samoilov.archiver.Xray.Kind
import icu.samoilov.archiver.engine.Entry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.util.zip.CRC32
import java.util.zip.DeflaterOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.random.Random

class LookTest {
    @get:Rule val folder = TemporaryFolder()

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    @Test fun kindIsToldByTheBytes() {
        assertEquals(Kind.Jpeg, Xray.kind(bytes(0xFF, 0xD8, 0xFF, 0xE0)))
        assertEquals(Kind.Pdf, Xray.kind("rubbish\n%PDF-1.4".toByteArray()))
        assertEquals(Kind.Seven, Xray.kind(bytes(0x37, 0x7A, 0xBC, 0xAF, 0x27, 0x1C)))
        assertEquals(Kind.Tar, Xray.kind(ByteArray(600).also { "ustar".toByteArray().copyInto(it, 257) }))
        assertEquals(Kind.Mp4, Xray.kind(bytes(0, 0, 0, 24) + "ftypisom".toByteArray()))
        assertEquals(Kind.Heif, Xray.kind(bytes(0, 0, 0, 24) + "ftypheic".toByteArray()))
        assertEquals(Kind.Text, Xray.kind("Привет\n".toByteArray()))
        assertEquals(Kind.Text, Xray.kind("Привет".toByteArray(charset("windows-1251"))))
        assertEquals(Kind.Script, Xray.kind("#!/bin/sh\n".toByteArray()))
        assertEquals(Kind.Unknown, Xray.kind(bytes(1, 2, 3, 4)))
        assertEquals(Kind.Unknown, Xray.kind(ByteArray(0)))
        // Any beginning at all, cut anywhere.
        val random = Random(7)
        repeat(20_000) { Xray.kind(random.nextBytes(random.nextInt(40))); Xray.machine(random.nextBytes(random.nextInt(80))) }
    }

    @Test fun onlyAWrongNameIsCalledWrong() {
        assertTrue(Xray.lies("doc.pdf", Kind.Zip))
        assertTrue(Xray.lies("doc.pdf", Kind.Apk))
        assertTrue(Xray.lies("photo.jpg", Kind.Exe))
        assertTrue(Xray.lies("photo.jpg", Kind.Png))
        assertTrue(Xray.lies("film.mp4", Kind.Html))
        assertTrue(Xray.lies("photo", Kind.Exe))
        for ((name, kind) in listOf("a.zip.001" to Kind.Zip, "a.tar.gz.001" to Kind.Gzip, "a.r00" to Kind.Rar, "ring.m4r" to Kind.Mp4, "x.cr3" to Kind.Raw, "server.key" to Kind.Text, "deck.key" to Kind.Zip)) assertFalse("$name $kind", Xray.lies(name, kind))
        for ((name, kind) in listOf("a.PDF" to Kind.Pdf, "a.docx" to Kind.Word, "a.cbz" to Kind.Zip, "save.dat" to Kind.Zip, "history" to Kind.Sqlite, "notes.md" to Kind.Text, "main.kt" to Kind.Text,
            "a.fb2" to Kind.Xml, "a.epub" to Kind.Epub, "x.bin" to Kind.Unknown, "index.html" to Kind.Text, "a.m4a" to Kind.Mp4, "data.csv" to Kind.Text)) assertFalse("$name $kind", Xray.lies(name, kind))
    }

    @Test fun namesThatHideAProgram() {
        assertEquals(Xray.Trick.Double, Xray.trick("Счёт.pdf.exe"))
        assertEquals(Xray.Trick.Double, Xray.trick("a/photo.JPG .scr"))
        assertEquals(Xray.Trick.Turned, Xray.trick("photo\u202Egpj.exe"))
        for (name in listOf("setup.exe", "app.v1.2.apk", "report.final.pdf", "a.tar.gz", "jquery.min.js")) assertNull(name, Xray.trick(name))
    }

    @Test fun whatAPdfDoes() {
        fun words(text: String) = Xray.pdf(text.byteInputStream())
        assertEquals(setOf(Inside.Script, Inside.Opens), words("<</OpenAction<</S/JavaScript/JS(app.alert(1))>>>>"))
        assertEquals(setOf(Inside.Script), words("<</S/J#61vaScript>>"))
        assertEquals(emptySet<Inside>(), words("<</Type/Page/JSON 1/Launcher 2/AAB 3>>"))
        // Across the edge of what is read at once.
        assertEquals(setOf(Inside.Launch), words("x".repeat((1 shl 20) - 3) + "/Launch "))
        val packed = ByteArrayOutputStream().also { out -> DeflaterOutputStream(out).use { it.write("<</S/JavaScript/JS 5 0 R>>".toByteArray()) } }.toByteArray()
        val file = folder.newFile("a.pdf")
        file.writeBytes("%PDF-1.7\n1 0 obj<</Type/ObjStm/Filter/FlateDecode>>stream\r\n".toByteArray() + packed + "\nendstream".toByteArray())
        assertEquals(emptySet<Inside>(), file.inputStream().use { Xray.pdf(it) })
        val found = mutableSetOf<Inside>()
        assertTrue(RandomAccessFile(file, "r").use { Xray.packedPdf(it, found) })
        assertEquals(setOf(Inside.Script), found)
        // The kind of the stream spelled in numbers, a stream that is cut, and a file too big to hold.
        file.writeBytes(String(file.readBytes(), Charsets.ISO_8859_1).replace("ObjStm", "Obj#53tm").toByteArray(Charsets.ISO_8859_1))
        found.clear()
        assertTrue(RandomAccessFile(file, "r").use { Xray.packedPdf(it, found) })
        assertEquals(setOf(Inside.Script), found)
        assertFalse(RandomAccessFile(file, "r").use { Xray.packedPdf(it, found, most = 50) })
        file.writeBytes(file.readBytes().dropLast(25).toByteArray())
        assertFalse(RandomAccessFile(file, "r").use { Xray.packedPdf(it, found) })
    }

    @Test fun packedBytesAreNotWords() {
        // Three letters that mean a script, inside of something compressed, over the edges of what is read at once.
        for (at in listOf(0, 10, (1 shl 20) - 40, (1 shl 20) - 3, (1 shl 20) + 5)) {
            val body = ByteArray(3 shl 20) { 'x'.code.toByte() }.also { "/JS ".toByteArray().copyInto(it, at) }
            val inside = "%PDF-1.4 <</Length 9>>\nstream\n".toByteArray() + body + "\nendstream".toByteArray()
            assertEquals("$at", emptySet<Inside>(), Xray.pdf(inside.inputStream()))
            assertEquals("$at", setOf(Inside.Script), Xray.pdf((inside + " <</S/JavaScript>> ".toByteArray()).inputStream()))
        }
    }

    private fun zip(name: String, vararg entries: Pair<String, ByteArray>): File = folder.root.resolve(name).also { file ->
        file.parentFile!!.mkdirs()
        ZipOutputStream(file.outputStream()).use { out -> for ((path, data) in entries) { out.putNextEntry(ZipEntry(path)); out.write(data); out.closeEntry() } }
    }

    @Test fun documentsWithMacros() {
        val rel = """<Relationships><Relationship Id="1" Type="http://x/hyperlink" Target="http://a" TargetMode="External"/>%s</Relationships>"""
        fun look(vararg entries: Pair<String, String>) = ZipFile(zip("d${System.nanoTime()}.docx", *entries.map { it.first to it.second.toByteArray() }.toTypedArray())).use(Xray::office)
        assertEquals(emptySet<Inside>(), look("word/document.xml" to "x", "word/_rels/document.xml.rels" to rel.format("")))
        assertEquals(setOf(Inside.Macros), look("word/vbaProject.bin" to "x"))
        assertEquals(setOf(Inside.Remote), look("word/_rels/settings.xml.rels" to rel.format("""<Relationship Id="2" Type="http://x/attachedTemplate" Target="http://b/t.dotm" TargetMode="External"/>""")))
        assertEquals(Kind.Word, Xray.zipKind(setOf("[Content_Types].xml", "word/document.xml"), null))
        assertEquals(Kind.Apk, Xray.zipKind(setOf("AndroidManifest.xml", "classes.dex"), null))
        assertEquals(Kind.Epub, Xray.zipKind(setOf("mimetype"), "application/epub+zip"))
    }

    @Test fun entropyTellsPackedFromPlain() {
        assertEquals(0f, Xray.entropy(ByteArray(1000)), 0f)
        assertEquals(8f, Xray.entropy(ByteArray(25_600) { it.toByte() }), .001f)
        assertTrue(Xray.entropy(Random(1).nextBytes(16384)) > 7.9f)
        for (size in listOf(0, 1, 16384, 16385, 3_000_000)) {
            val file = folder.newFile().also { it.writeBytes(ByteArray(size)) }
            val parts = RandomAccessFile(file, "r").use { Xray.entropy(it) }
            assertTrue(parts.size <= 64 && parts.isEmpty() == (size == 0) && parts.all { it == 0f })
        }
    }

    // --- tidying

    private fun entry(path: String, data: ByteArray?) = Entry(path, data == null, data?.size?.toLong(), null, false, crc = data?.let { "%08X".format(CRC32().apply { update(it) }.value) })
    private fun put(path: String, data: ByteArray) = folder.root.resolve(path).also { it.parentFile!!.mkdirs(); it.writeBytes(data) }
    private val one = "one".toByteArray()
    private val two = "two!".toByteArray()
    private fun proof(entries: List<Entry>, name: String = "set") = Tidy.place(entries, folder.root, name)?.let { runBlocking { Tidy.proof(it) } }

    @Test fun unpackedOnlyWhenEveryFileIsThereAndTheSame() {
        val entries = listOf(entry("a.txt", one), entry("in", null), entry("in/b.txt", two), entry("empty", ByteArray(0)))
        assertNull(proof(entries))
        put("set/a.txt", one); put("set/in/b.txt", two)
        assertNull("one file is missing", proof(entries))
        put("set/empty", ByteArray(0))
        assertEquals(3, proof(entries)!!.size)
        put("set/in/b.txt", "TWO!".toByteArray())
        assertNull("same size, other content", proof(entries))
        folder.root.resolve("set/in/b.txt").delete(); folder.root.resolve("set/in/b.txt").mkdirs()
        assertNull("a folder instead of a file", proof(entries))
    }

    @Test fun theOnlyFolderAtTheTopMayBeLeftOut() {
        val entries = listOf(entry("Album/1.txt", one), entry("Album/2.txt", two))
        put("set/1.txt", one); put("set/2.txt", two)
        assertNotNull(proof(entries))
        put("Album/1.txt", one); put("Album/2.txt", two)
        folder.root.resolve("set").sweep()
        assertNotNull(proof(entries))
    }

    @Test fun whatCannotBeProvedIsNotProposed() {
        put("set/a.txt", one)
        assertNull("no sum", proof(listOf(entry("a.txt", one).copy(crc = null))))
        assertNull("no size", proof(listOf(entry("a.txt", one).copy(size = null))))
        assertNull("nothing but folders", proof(listOf(entry("in", null))))
        assertNull("out of its folder", proof(listOf(entry("../set/a.txt", one))))
        assertNull("two of one name", proof(listOf(entry("a.txt", one), entry("a.txt", one))))
        put("set/b", two)
        java.nio.file.Files.createSymbolicLink(folder.root.resolve("set/c").toPath(), folder.root.resolve("set/b").toPath())
        assertNull("a link", proof(listOf(entry("c", two))))
    }

    @Test fun nothingGoesWhenItHasChangedSince() {
        val archive = put("set.zip", ByteArray(50))
        val copy = put("set/a.txt", one)
        val find = Tidy.Find(Tidy.Why.Unpacked, listOf(archive), 50, proof = proof(listOf(entry("a.txt", one)))!!)
        assertTrue(Tidy.still(find))
        copy.setLastModified(1_000_000)
        assertFalse(Tidy.still(find))
        copy.delete()
        assertFalse(Tidy.still(find))
    }

    @Test fun numberedBackupsAreNotParts() = runBlocking {
        // Each is an archive by itself: what lies unpacked is only the first of them.
        zip("backup.001", "a.txt" to one); zip("backup.002", "b.txt" to two); put("backup/a.txt", one)
        val found = mutableListOf<Tidy.Find>()
        Tidy.find(folder.root, System.currentTimeMillis(), {}, { found += it }, { file, read ->
            val entries = ZipFile(file).use { zip -> zip.entries().asSequence().map { Entry(it.name, false, it.size, null, false, crc = "%08X".format(it.crc)) }.toList() }
            read(icu.samoilov.archiver.engine.Archive(file, entries, null, null, false, icu.samoilov.archiver.engine.Archive.Core.Rust))
        }, { null })
        assertEquals(listOf("backup.001"), found.flatMap { it.files }.map { it.name })
    }

    @Test fun foldersOfArchivesAreCalledLikeThem() {
        for ((name, bare) in listOf("a.zip" to "a", "a.tar.gz" to "a", "book.part1.rar" to "book", "x.7z.001" to "x", "v1.2.zip" to "v1.2", "noext" to "noext")) assertEquals(bare, Tidy.bare(name))
    }

    @Test fun findsByItself() = runBlocking {
        put("old.crdownload", one).setLastModified(1); put("new.crdownload", one)
        zip("set.zip", "a.txt" to one); put("set/a.txt", one); zip("other.zip", "a.txt" to one, "b.txt" to two)
        put("disk.7z.002", two); put("disk.7z.001", one); put("disk.7z.004", two)
        val found = mutableListOf<Tidy.Find>()
        Tidy.find(folder.root, System.currentTimeMillis(), {}, { found += it }, { file, read ->
            val entries = ZipFile(file).use { zip -> zip.entries().asSequence().map { Entry(it.name, false, it.size, null, false, crc = "%08X".format(it.crc)) }.toList() }
            read(icu.samoilov.archiver.engine.Archive(file, entries, null, null, false, icu.samoilov.archiver.engine.Archive.Core.Rust))
        }, { null })
        assertEquals(mapOf("old.crdownload" to Tidy.Why.Unfinished, "set.zip" to Tidy.Why.Unpacked, "disk.7z.001" to Tidy.Why.Parts), found.associate { it.key.name to it.why })
    }
}
