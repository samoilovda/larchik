package icu.samoilov.archiver

import icu.samoilov.archiver.install.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class InstallTest {
    @get:Rule val temp = TemporaryFolder()
    private val phone = Device(listOf("arm64-v8a", "armeabi-v7a"), 440, listOf("ru", "es"), 35)

    private fun zip(vararg entries: Pair<String, ByteArray>, stored: Boolean = false): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((name, data) in entries) {
                val entry = ZipEntry(name)
                if (stored) {
                    entry.method = ZipEntry.STORED
                    entry.size = data.size.toLong()
                    entry.crc = CRC32().apply { update(data) }.value
                }
                zip.putNextEntry(entry)
                zip.write(data)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun file(name: String, data: ByteArray) = temp.root.resolve(name).apply { writeBytes(data) }
    private fun rejected(problem: Problem, block: () -> Unit) {
        assertEquals(problem, assertThrows(Invalid::class.java, block).problem)
    }

    /** Minimal binary XML with a UTF-8 string pool and typed integer attributes. */
    private fun apk(split: String = "", pkg: String = "example.app", code: Int = 10, sdk: Int = 30): ByteArray {
        val strings = listOf("manifest", "package", pkg, "versionCode", "split", split, "uses-sdk", "minSdkVersion", "application", "label", "Example")
        val xml = ByteBuffer.allocate(2048).order(ByteOrder.LITTLE_ENDIAN)
        with(xml) {
            putInt(0x00080003).putInt(0)
            putInt(0x001c0001).putInt(0).putInt(strings.size).putInt(0).putInt(256)
            putInt(28 + 4 * strings.size).putInt(0)
            val start = position() + 4 * strings.size
            position(start)
            strings.forEachIndexed { i, s ->
                putInt(36 + 4 * i, position() - start)
                put(s.length.toByte()).put(s.length.toByte()).put(s.toByteArray()).put(0)
            }
            while (position() % 4 != 0) put(0)
            putInt(12, position() - 8)
            fun tag(name: Int, vararg attrs: Pair<Int, Int>) {
                putInt(0x00100102).putInt(36 + 20 * attrs.size).putLong(0).putInt(-1).putInt(name)
                putInt(0x00140014).putInt(attrs.size).putInt(0)
                attrs.forEach { (key, value) ->
                    putInt(-1).putInt(key).putInt(-1).putInt(if (key == 3 || key == 7) 0x10000008 else 0x03000008).putInt(value)
                }
            }
            fun end(name: Int) { putInt(0x00100103).putInt(24).putLong(0).putInt(-1).putInt(name) }
            tag(0, 1 to 2, 3 to code, 4 to 5)
            tag(6, 7 to sdk)
            end(6)
            tag(8, 9 to 10)
            end(8)
            end(0)
            putInt(4, position())
        }
        return zip("AndroidManifest.xml" to xml.array().copyOf(xml.position()))
    }

    @Test fun ordinaryArchivesStayArchives() {
        assertNull(inspect(file("book.zip", zip("readme" to byteArrayOf())), phone))
        assertNull(inspect(file("book.txt", "text".toByteArray()), phone))
        assertEquals(Format.Apk, inspect(file("renamed.zip", apk()), phone)!!.format)
        assertEquals("Example", inspect(file("single.apk", apk()), phone)!!.label)
        assertNull(Storage.delivery(listOf("a.apks"), compress = true).first)
        assertTrue(appExtensions.all { Storage.isArchive("test.$it") })
    }

    @Test fun bundleChoosesModernSplitsAndKeepsFeatures() {
        val data = zip("toc.pb" to byteArrayOf(), "standalones/standalone.apk" to apk(),
            "splits/base-master.apk" to apk(), "splits/maps-master.apk" to apk("maps"),
            "splits/maps-es.apk" to apk("maps.config.es"), "splits/base-en.apk" to apk("config.en"), stored = true)
        val app = inspect(file("x.apks", data), phone)!!
        assertEquals(Format.Bundle, app.format)
        assertEquals(setOf(null, "maps", "maps.config.es"), app.parts.map { it.manifest.split }.toSet())
        assertNull(app.parts.first().manifest.split)
    }

    @Test fun saiMatchesAbiDensityAndAllPhoneLanguages() {
        val configs = listOf("armeabi_v7a", "arm64_v8a", "x86_64", "xxhdpi", "mdpi", "xhdpi", "en", "es", "ru", "unknown")
        val entries = configs.map { "split_config.$it.apk" to apk("config.$it") }
        val app = inspect(file("sai.zip", zip("base.apk" to apk(), *entries.toTypedArray())), phone)!!
        assertEquals(Format.Flat, app.format)
        assertEquals(setOf(null, "config.arm64_v8a", "config.xxhdpi", "config.es", "config.ru", "config.unknown"), app.parts.map { it.manifest.split }.toSet())
    }

    @Test fun xapkUsesActualPackageAndNeverWritesObb() {
        val base = apk()
        val obb = "Android/obb/example.app/main.10.example.app.obb"
        val data = zip("manifest.json" to """{"package_name":"fake.app"}""".toByteArray(), "x.apk" to base, obb to byteArrayOf(1))
        val app = inspect(file("x.apkm", data), phone)!!
        assertEquals(Format.Xapk, app.format)
        assertEquals(listOf(obb), app.obb)
        assertEquals("example.app", app.app.packageName)
        val out = ByteArrayOutputStream()
        app.writeParts({}, {}) { index, size, copy ->
            assertEquals(0, index)
            assertEquals(base.size.toLong(), size)
            copy(out)
        }
        assertArrayEquals(base, out.toByteArray())
    }

    @Test fun ordinaryAndEncryptedApkm() {
        val data = zip("info.json" to "{}".toByteArray(), "base.apk" to apk())
        assertEquals(Format.Apkm, inspect(file("x.apkm", data), phone)!!.format)
        rejected(Problem.Encrypted) { inspect(file("old.apkm", "encrypted".toByteArray()), phone) }
        val at = data.toString(Charsets.ISO_8859_1).indexOf("PK\u0001\u0002")
        data[at + 8] = 1
        rejected(Problem.Encrypted) { inspect(file("locked.apks", data), phone) }
    }

    @Test fun noGuessingBetweenBases() {
        rejected(Problem.SeveralBases) { inspect(file("x.apks", zip("one.apk" to apk(), "two.apk" to apk())), phone) }
        rejected(Problem.MissingBase) { inspect(file("x.apks", zip("split.apk" to apk("config.ru"))), phone) }
        rejected(Problem.MissingBase) { inspect(file("x.apk", apk("config.ru")), phone) }
    }

    @Test fun incompatibleBeforeWriting() {
        rejected(Problem.Android) { inspect(file("x.apk", apk(sdk = 36)), phone) }
        rejected(Problem.Processor) { inspect(file("x.apks", zip("base.apk" to apk(), "other.apk" to apk("config.x86"))), phone) }
        rejected(Problem.Mixed) { inspect(file("x.apks", zip("base.apk" to apk(), "other.apk" to apk("config.en", code = 9))), phone) }
        rejected(Problem.Mixed) { inspect(file("x.apks", zip("base.apk" to apk(), "other.apk" to apk("maps", pkg = "foreign.app"))), phone) }
    }

    @Test fun unsafeAndDuplicateEntries() {
        for (path in listOf("../x.apk", "/x.apk", "a\\b.apk", "a/../b.apk", "D:/x.apk")) {
            rejected(Problem.Damaged) { inspect(file("x.apks", zip(path to apk())), phone) }
        }
        val data = zip("base.apk" to apk(), "fake.apk" to apk())
        val same = data.toString(Charsets.ISO_8859_1).replace("fake.apk", "base.apk").toByteArray(Charsets.ISO_8859_1)
        rejected(Problem.Damaged) { inspect(file("x.apks", same), phone) }
        rejected(Problem.Damaged) { inspect(file("x.apks", zip("base.apk" to apk(), "a.apk" to apk("maps"), "b.apk" to apk("maps"))), phone) }
    }

    @Test fun truncatedOversizedOrChanged() {
        val data = zip("base.apk" to apk())
        rejected(Problem.Damaged) { inspect(file("x.apks", data.copyOf(data.size - 8)), phone) }
        rejected(Problem.Damaged) { inspect(file("x.apk", zip("AndroidManifest.xml" to ByteArray(2_100_000))), phone) }
        val app = inspect(file("x.apks", data), phone)!!
        app.source.appendBytes(byteArrayOf(0))
        rejected(Problem.Damaged) { app.writeParts({}, {}) { _, _, _ -> fail() } }
    }

    @Test fun declaredSizeMustMatchTheActualStream() {
        val data = zip("base.apk" to apk())
        val at = data.toString(Charsets.ISO_8859_1).indexOf("PK\u0001\u0002")
        data[at + 24] = data[at + 24].dec()
        rejected(Problem.Damaged) { inspect(file("x.apks", data), phone) }
    }

    @Test fun limitsPartsAndMetadata() {
        val many = Array(513) { "part$it.apk" to byteArrayOf() }
        rejected(Problem.Damaged) { inspect(file("x.apks", zip(*many)), phone) }
        val large = ByteArray(2_100_000)
        rejected(Problem.Damaged) { inspect(file("x.xapk", zip("manifest.json" to large, "base.apk" to apk())), phone) }
        assertNull(inspect(file("x.apkm", zip("icon.png" to large, "base.apk" to apk())), phone)!!.icon)
    }

    @Test fun badIconDoesNotPreventInstallation() {
        val data = zip("base.apk" to apk(), "icon.png" to byteArrayOf(1, 2, 3), stored = true)
        val at = data.toString(Charsets.ISO_8859_1).indexOf("icon.png")
        data[at + 8] = 0
        val app = inspect(file("x.xapk", data), phone)!!
        assertEquals("example.app", app.app.packageName)
        assertNull(app.icon)
    }

    @Test fun featureAndBaseMustAgreeOnAbi() {
        val data = zip("base.apk" to apk(), "a.apk" to apk("config.arm64_v8a"), "b.apk" to apk("config.armeabi_v7a"),
            "maps.apk" to apk("maps"), "c.apk" to apk("maps.config.armeabi_v7a"))
        val source = file("x.apks", data)
        val app = inspect(source, phone)!!
        assertEquals(setOf(null, "maps", "config.armeabi_v7a", "maps.config.armeabi_v7a"), app.parts.map { it.manifest.split }.toSet())
        rejected(Problem.Processor) { inspect(source, phone.copy(abis = listOf("arm64-v8a"))) }
    }

    @Test fun readsALateManifestFromADeflatedApk() {
        val xml = java.util.zip.ZipInputStream(apk().inputStream()).use { it.nextEntry; it.readBytes() }
        val padding = ByteArray(160_000) { it.toByte() }
        val base = zip("classes.dex" to padding, "AndroidManifest.xml" to xml, "assets/data" to padding, stored = true)
        val data = zip("base.apk" to base, "split_config.es.apk" to apk("config.es"))
        val app = inspect(file("x.apks", data), phone)!!
        val writes = mutableListOf<ByteArray>()
        var done = 0L
        app.writeParts({}, { done = it }) { i, size, copy ->
            val out = ByteArrayOutputStream()
            copy(out)
            assertEquals(writes.size, i)
            assertEquals(size, out.size().toLong())
            writes.add(out.toByteArray())
        }
        assertEquals(app.size, done)
        assertEquals(2, writes.size)
        assertArrayEquals(base, writes[0])
    }

    @Test fun crcIsCheckedEvenWhenSizesMatch() {
        val data = zip("base.apk" to apk())
        val at = data.toString(Charsets.ISO_8859_1).indexOf("PK\u0001\u0002")
        data[at + 16] = data[at + 16].inc()
        val app = inspect(file("x.apks", data), phone)!!
        rejected(Problem.Damaged) { app.writeParts({}, {}) { _, _, copy -> copy(ByteArrayOutputStream()) } }
    }

    @Test fun cancellingStopsTheStream() {
        val app = inspect(file("x.apk", apk()), phone)!!
        assertThrows(CancellationException::class.java) {
            app.writeParts({ throw CancellationException() }, {}) { _, _, _ -> fail() }
        }
    }

    @Test fun ignoresOtherSessionsAndMissingIds() {
        assertFalse(acceptsSession(100, 101))
        assertFalse(acceptsSession(-1, -1))
        assertTrue(acceptsSession(100, 100))
    }

    @Test fun specificErrorsBeatGenericStatus() {
        assertEquals(Problem.Older, failure("INSTALL_FAILED_VERSION_DOWNGRADE"))
        assertEquals(Problem.Signature, failure("INSTALL_FAILED_UPDATE_INCOMPATIBLE"))
        assertEquals(Problem.Space, failure("write failed: ENOSPC"))
        assertEquals(Problem.Processor, failure("INSTALL_FAILED_NO_MATCHING_ABIS"))
        assertEquals(Problem.Damaged, failure("INSTALL_PARSE_FAILED_BAD_MANIFEST"))
        assertEquals(Problem.Blocked, failure("INSTALL_FAILED_USER_RESTRICTED", Problem.Cancelled))
        assertEquals(Problem.Cancelled, failure("INSTALL_FAILED_ABORTED"))
        assertEquals(Problem.Failed, failure("unexpected"))
    }

    @Test fun gameFilesGoOnlyUnderTheNamesAndroidLooksFor() {
        assertEquals("main.2.example.app.obb", obbName("Android/obb/example.app/main.2.example.app.obb", "example.app"))
        for (name in listOf("main.2.other.app.obb", "main.2.exampleXapp.obb", "x/evil.obb", "main.2.example.app.obb.apk")) assertNull(obbName(name, "example.app"))

        val name = "Android/obb/example.app/main.2.example.app.obb"
        val set = file("g.xapk", zip("example.app.apk" to apk(), name to ByteArray(9000) { it.toByte() }))
        val place = temp.root.resolve("obb/example.app")
        copyExtras(set, listOf(name), "example.app", place, {}) { _, _ -> }
        assertEquals(listOf("main.2.example.app.obb"), place.list()!!.toList())
        assertArrayEquals(ByteArray(9000) { it.toByte() }, place.resolve("main.2.example.app.obb").readBytes())
        rejected(Problem.Damaged) { copyExtras(set, listOf("example.app.apk"), "example.app", place, {}) { _, _ -> } }
    }

    @Test fun halfAGameFileIsNotLeftBehind() {
        val name = "main.2.example.app.obb"
        val data = zip("example.app.apk" to apk(), name to ByteArray(9000), stored = true)
        val at = data.toString(Charsets.ISO_8859_1).lastIndexOf("PK\u0001\u0002")
        data[at + 16] = data[at + 16].inc()
        val place = temp.root.resolve("half")
        rejected(Problem.Damaged) { copyExtras(file("h.xapk", data), listOf(name), "example.app", place, {}) { _, _ -> } }
        assertEquals(0, place.list()!!.size)
    }
}
