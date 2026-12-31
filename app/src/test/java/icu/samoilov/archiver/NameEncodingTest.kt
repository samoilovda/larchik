package icu.samoilov.archiver

import icu.samoilov.archiver.engine.Entry
import icu.samoilov.archiver.engine.Archive
import icu.samoilov.archiver.engine.Listing
import icu.samoilov.archiver.engine.NameDetector
import icu.samoilov.archiver.engine.NameEncoding
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NameEncodingTest {
    private fun raw(encoding: NameEncoding, name: String) = name.toByteArray(encoding.charset!!).joinToString("") { b ->
        val c = b.toInt() and 0xFF
        (if (c in 0x20..0x7E && c != 0x5C) c else 0x2800 + c).toChar().toString()
    }
    private fun reads(encoding: NameEncoding?, name: String, stored: NameEncoding) =
        encoding?.decode(name.toByteArray(stored.charset!!)) == name

    // One letter is not enough to tell: the byte of "я" in 866 is "п" in 1251.
    private val russian = listOf(
        "Лето.txt", "Договор аренды.docx", "СМЕТА.TXT", "ПРИКАЗ.TXT", "отчёт.pdf", "Фото/Море и горы.jpg",
        "Щука.doc", "Съёмка объекта.mp4", "Юля и Эдик.jpg", "Хор.mp3", "план.xls", "ФОТО/ЁЖ.JPG", "Zoom встреча 5.mp4",
        "Счёт №5 «Ромашка» — копия.txt".replace("«", "").replace("»", "").replace("—", "-"),
    )

    @Test fun russianNamesAlone() {
        for (name in russian) for (stored in listOf(NameEncoding.CyrillicDos, NameEncoding.CyrillicWindows))
            assertEquals("$name in $stored", stored, NameDetector.detect(listOf(raw(stored, name)), listOf("ru", "en")))
    }

    @Test fun everydayNames() {
        val cases = mapOf(
            NameEncoding.ChineseSimplified to listOf("图片.jpg", "新建文件夹/照片1.jpg", "合同2024.docx", "周杰伦 - 晴天.mp3", "使用说明.txt", "第01集.mp4"),
            NameEncoding.ChineseTraditional to listOf("新增資料夾/圖片.jpg", "使用說明.txt", "會議記錄.docx", "報告.pdf", "第01集.mp4"),
            NameEncoding.Japanese to listOf("新しいフォルダー/写真.jpg", "はじめにお読みください.txt", "ソース一覧表.txt", "請求書.pdf", "第01話「能力」.mp4", "テスト.txt"),
            NameEncoding.Korean to listOf("새 폴더/사진.jpg", "사용설명서.txt", "계약서.docx", "보고서 최종.hwp", "제01화.mp4"),
            NameEncoding.WesternDos to listOf("Müller Übersicht.txt", "Größe.txt", "niño.txt", "canción.mp3", "Facture été.pdf"),
            NameEncoding.WesternWindows to listOf("Müller Übersicht.txt", "Größe.txt", "niño.txt", "canción.mp3", "Facture été.pdf"),
        )
        val wrong = cases.flatMap { (stored, names) -> names.mapNotNull { name ->
            val found = NameDetector.detect(listOf(raw(stored, name)), listOf("ru", "en"))
            if (reads(found, name, stored)) null else "$name $stored -> $found"
        } }
        println("EVERYDAY wrong: $wrong")
        for ((stored, names) in cases) assertEquals(stored, NameDetector.detect(names.map { raw(stored, it) }, listOf("ru", "en")))
        assertTrue(wrong.toString(), wrong.size <= 2)
    }

    @Test fun measured() {
        val encodings = NameEncoding::class.java.getResourceAsStream("/names.models")!!.bufferedReader().readLines()
            .associate { l -> l.split('\t').let { it[0] to it[1].split(' ').map { c -> NameEncoding.entries.first { e -> e.charsetName == c } } } }
        val names = NameEncodingTest::class.java.getResourceAsStream("/names.tsv")!!.bufferedReader().readLines()
            .map { it.split('\t') }.groupBy({ it[0] }, { it[1] })
        val report = StringBuilder()
        for ((language, list) in names) for (stored in encodings.getValue(language)) {
            fun right(size: Int, preferred: List<String>) = list.chunked(size).let { sets ->
                sets.count { set ->
                    val found = NameDetector.detect(set.map { raw(stored, it) }, preferred)
                    set.all { reads(found, it, stored) }
                } * 100 / sets.size
            }
            if (language == "ru" && stored != NameEncoding.CyrillicKoi) assertTrue("$stored", right(1, listOf("ru", "en")) >= 98)
            assertTrue("$language $stored", right(5, listOf("ru", "en")) >= 97)
            val ofFive = right(5, listOf("ru", "en"))
            report.append("RATE %-8s %-20s one %3d%%  one, own phone %3d%%  five %3d%%\n".format(language, stored, right(1, listOf("ru", "en")), right(1, listOf(language)), ofFive))
        }
        print(report)
    }

    @Test fun nothingToChoose() {
        assertEquals(null, NameDetector.detect(listOf("a.txt", "Привет.txt")))
        for (name in listOf("Лето.txt", "图片.jpg", "写真.jpg", "사진.jpg", "Größe.txt", "é.txt"))
            assertEquals(name, NameEncoding.Utf8, NameDetector.detect(listOf(raw(NameEncoding.Utf8, name))))
    }

    @Test fun listing() {
        val entries = Listing.parse("Path = a/b/c = d.txt\nFolder = -\nSize = 5\n\nPath = a\nFolder = +\nSize = 0\n\nPath = z.txt\nFolder = -\nSize = 7\nEncrypted = +\n\n")
        assertEquals(listOf("a", "z.txt"), Listing.children(entries, "").map { it.path })
        assertEquals(listOf("a/b"), Listing.children(entries, "a").map { it.path })
        assertEquals("a/b/c = d.txt", Listing.children(entries, "a/b").single().path)
        assertEquals(true, entries.last().encrypted)
    }

    @Test fun samplesFromDifferentFolders() {
        fun raw(name: String) = NameDetector.raw(name.toByteArray(NameEncoding.CyrillicDos.charset!!))
        val names = listOf("А/Договор аренды.txt", "А/Акт сверки счетов.txt", "Б/Смета.txt", "Б/readme.txt", "В/Смета.txt", "plain/a.txt").map(::raw)
        val samples = NameDetector.samples(names).map(NameEncoding.CyrillicDos::read)
        assertEquals(3, samples.size); assertEquals(3, samples.distinct().size); assertEquals(true, "Смета.txt" in samples)
        assertEquals(emptyList<String>(), NameDetector.samples(listOf("a.txt")))
    }

    private fun searching(query: String): ArchiverModel.OpenArchive {
        val file = java.io.File("a.zip")
        val entries = listOf("a/pdf/one", "b/two.pdf", "b/three").map { Entry(it, false, 5, null, true) }
        return ArchiverModel.OpenArchive(file, java.io.File("."), Archive(file, entries, null, null, false, Archive.Core.Rust), finding = query)
    }

    @Test fun extractWhatWasFound() {
        val open = searching("pdf")
        val found = open.found(ArchiverModel.Order.Name)
        assertEquals(null, open.extraction(emptySet(), null, false))
        assertEquals(null, open.extraction(emptySet(), emptyList(), false))
        val paths = open.extraction(emptySet(), found, false)!!.paths
        assertEquals(listOf("a/pdf", "b/two.pdf"), paths)
        assertEquals(listOf("a/pdf/one", "b/two.pdf"), open.content.files(paths).map { it.path })
        assertEquals(listOf("b/three"), open.extraction(setOf("b/three"), found, false)!!.paths)
        val all = searching("*")
        val matches = all.found(ArchiverModel.Order.Name)
        assertEquals(matches.map { it.path }, all.extraction(emptySet(), matches, false)!!.paths)
    }

    @Test fun hiddenSwitchDoesNothing() {
        val open = searching("pdf")
        fun flat(vararg paths: String) = open.extraction(paths.toSet(), null, true)!!.flat
        assertEquals(false, flat("b/three"))
        assertEquals(false, flat("b/two.pdf", "b/three"))
        assertEquals(true, flat("a/pdf/one", "b/three"))
        assertEquals(true, flat("a"))
        assertEquals(false, open.extraction(emptySet(), open.found(ArchiverModel.Order.Name), true)!!.flat)
    }

    @Test fun orderInAnArchive() {
        fun entry(path: String, size: Long) = Entry(path, false, size, "2026-01-0$size", false)
        val open = ArchiverModel.OpenArchive(java.io.File("a.zip"), java.io.File("."), Archive(java.io.File("a.zip"), listOf(entry("small/1.pdf", 1), entry("big/2.PDF", 5), entry("a.txt", 3), entry("b.txt", 4), entry("small/1.pdf", 1)), null, null, false, Archive.Core.Rust))
        fun shown(order: ArchiverModel.Order) = open.shown(order).map { it.path }
        assertEquals(listOf("big", "small", "a.txt", "b.txt"), shown(ArchiverModel.Order.Name)); assertEquals(listOf("small", "big", "b.txt", "a.txt"), shown(ArchiverModel.Order.NameBack))
        assertEquals(listOf("big", "small", "b.txt", "a.txt"), shown(ArchiverModel.Order.Size)); assertEquals(listOf("small", "big", "a.txt", "b.txt"), shown(ArchiverModel.Order.SizeBack))
        assertEquals(listOf("big/2.PDF", "small/1.pdf"), open.copy(finding = "*.pdf").found(ArchiverModel.Order.Name).map { it.path })
    }
}
