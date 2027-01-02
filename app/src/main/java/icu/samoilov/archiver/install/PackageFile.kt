package icu.samoilov.archiver.install

import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException
import java.util.zip.CRC32
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream

private const val MB = 1 shl 20
private const val MANIFEST = 2 * MB
private const val ICON = MB
private const val MAX_PARTS = 512

internal data class PackageFile(
    val source: File, val length: Long, val modified: Long, val format: Format, val parts: List<Part>,
    val label: String?, val icon: ByteArray?, val obb: List<String>,
) {
    val app get() = parts.first().manifest
    val size = parts.sumOf { it.size }
}

private fun checkFile(ok: Boolean) { if (!ok) invalid() }
private fun ByteBuffer.u16(at: Int) = getShort(at).toInt() and 65535
private fun ByteBuffer.u32(at: Int) = getInt(at).toLong() and 0xffffffffL

private class Entry(val name: String, val size: Long, val crc: Long, val offset: Long, val packed: Long, val method: Int)

private class Limited(input: InputStream, private var left: Long) : FilterInputStream(input) {
    override fun read(): Int = if (left == 0L) -1 else super.read().also { left-- }
    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (left == 0L) return -1
        return super.read(b, off, minOf(left, len.toLong()).toInt()).also { if (it > 0) left -= it }
    }
}

/** Random access for stored APKs, including those inside a set. Deflated ones are replayed from their start. */
private class Source(val size: Long, val tick: () -> Unit, val stream: (Long) -> InputStream) {
    private fun bytes(start: Long, length: Int, end: Boolean = false): ByteBuffer {
        checkFile(start >= 0 && length >= 0 && length <= size - start)
        val data = ByteArray(length)
        stream(start).use { input ->
            var at = 0
            while (at < length) {
                tick()
                val n = input.read(data, at, length - at)
                if (n <= 0) invalid()
                at += n
            }
            if (end) checkFile(input.read() == -1)
        }
        return ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
    }

    fun directory(): Map<String, Entry> {
        val tail = minOf(65557L, size).toInt()
        val end = bytes(size - tail, tail, end = true)
        val pos = (tail - 22 downTo 0).find { end.getInt(it) == 0x06054b50 && it + 22 + end.u16(it + 20) == tail } ?: invalid()
        val count = end.u16(pos + 10)
        val length = end.getInt(pos + 12)
        val start = end.u32(pos + 16)
        checkFile(length in 0..(12 * MB) && start + length == size - tail + pos && count < 65535 && end.getInt(pos + 4) == 0)
        val dir = if (length <= pos) end.apply { position(pos - length) }.slice().order(ByteOrder.LITTLE_ENDIAN) else bytes(start, length)
        val entries = HashMap<String, Entry>()
        var at = 0
        repeat(count) {
            tick()
            checkFile(at + 46 <= length && dir.getInt(at) == 0x02014b50)
            if (dir.u16(at + 8) and 0x41 != 0) invalid(Problem.Encrypted)
            val n = dir.u16(at + 28)
            val next = at + 46 + n + dir.u16(at + 30) + dir.u16(at + 32)
            checkFile(n in 1..1024 && next <= length)
            val name = dir.array().decodeToString(dir.arrayOffset() + at + 46, dir.arrayOffset() + at + 46 + n)
            val entry = Entry(name, dir.u32(at + 24), dir.u32(at + 16), dir.u32(at + 42), dir.u32(at + 20), dir.u16(at + 10))
            checkFile(entry.offset + 30 + n + entry.packed <= start && entries.put(name, entry) == null)
            at = next
        }
        checkFile(at == length)
        return entries
    }

    private fun InputStream.advance(count: Long) {
        if (count == 0L) return
        var left = count
        val buffer = ByteArray(65536)
        while (left > 0) {
            tick()
            val n = read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
            if (n <= 0) invalid()
            left -= n
        }
    }

    fun child(entry: Entry): Source {
        val name = entry.name.toByteArray()
        val local = bytes(entry.offset, 30 + name.size)
        if (local.u16(6) and 1 != 0) invalid(Problem.Encrypted)
        checkFile(local.getInt(0) == 0x04034b50 && local.u16(8) == entry.method && local.u16(26) == name.size)
        checkFile(name.indices.all { name[it] == local.get(30 + it) })
        if (local.u16(6) and 8 == 0) checkFile(local.u32(18) == entry.packed && local.u32(22) == entry.size && local.u32(14) == entry.crc)
        val start = entry.offset + 30 + name.size + local.u16(28)
        checkFile(start + entry.packed <= size)
        if (entry.method == 0) {
            checkFile(entry.packed == entry.size)
            return Source(entry.size, tick) { Limited(stream(start + it), entry.size - it) }
        }
        checkFile(entry.method == 8)
        return Source(entry.size, tick) { offset ->
            val input = Limited(stream(start), entry.packed)
            val inflater = Inflater(true)
            val decoded = object : InflaterInputStream(input, inflater, 65536) {
                override fun close() { try { super.close() } finally { inflater.end() } }
            }
            try {
                decoded.advance(offset)
                decoded
            } catch (e: Throwable) { decoded.close(); throw e }
        }
    }

    fun read(entry: Entry, limit: Int): ByteArray {
        checkFile(entry.size <= limit)
        val data = child(entry).bytes(0, entry.size.toInt(), end = true).array()
        checkFile(CRC32().apply { update(data) }.value == entry.crc)
        return data
    }

    /** Keep the inflater between a nested file header and its data, and between consecutive resources. */
    fun <T> scan(block: Source.() -> T): T {
        var position = 0L
        var cursor: InputStream? = null
        val view = Source(size, tick) { offset ->
            if (cursor == null || offset < position) {
                cursor?.close()
                cursor = stream(offset)
                position = offset
            }
            val input = checkNotNull(cursor)
            input.advance(offset - position)
            position = offset
            object : FilterInputStream(input) {
                override fun close() {}
                override fun read(): Int = super.read().also { if (it >= 0) position++ }
                override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) position += it }
            }
        }
        try { return view.block() } finally { cursor?.close() }
    }

    fun copy(out: OutputStream, crc: Long, progress: (Long) -> Unit) {
        val sum = CRC32()
        val buffer = ByteArray(256 * 1024)
        var total = 0L
        stream(0).use { input ->
            while (true) {
                tick()
                val n = input.read(buffer)
                if (n < 0) break
                total += n
                checkFile(n > 0 && total <= size)
                out.write(buffer, 0, n)
                if (crc >= 0) sum.update(buffer, 0, n)
                progress(total)
            }
        }
        checkFile(total == size && (crc < 0 || sum.value == crc))
    }
}

private fun RandomAccessFile.source(tick: () -> Unit) = Source(length(), tick) { offset ->
    seek(offset)
    object : InputStream() {
        override fun read() = this@source.read()
        override fun read(b: ByteArray, off: Int, len: Int) = this@source.read(b, off, len)
    }
}

private fun Source.part(entry: Entry?, entries: Map<String, Entry>): Part {
    val xml = entries["AndroidManifest.xml"] ?: invalid()
    val manifest = readManifest(read(xml, MANIFEST))
    val native = entries.keys.filter { it.startsWith("lib/") && it.endsWith(".so") }.map { it.substringAfter('/').substringBefore('/') }.toSet()
    checkFile(native.size <= 32 && native.all { it.length <= 64 })
    return Part(entry?.name.orEmpty(), size, entry?.crc ?: -1L, manifest, native)
}

private fun Source.optional(entry: Entry?, limit: Int): ByteArray? {
    if (entry == null || entry.size > limit) return null
    return try { read(entry, limit) }
    catch (e: CancellationException) { throw e }
    catch (_: Exception) { null }
}

private fun Source.artwork(entries: Map<String, Entry>, app: Manifest, languages: List<String>): Pair<String?, ByteArray?> {
    val table = optional(entries["resources.arsc"], 8 * MB)
    val label = app.label ?: table?.let { resource(it, app.labelId, languages, false) }
    val icon = table?.let { resource(it, app.iconId, languages, true) }
    return label to optional(entries[icon], ICON)
}

internal fun inspect(file: File, device: Device, tick: () -> Unit = {}): PackageFile? {
    val extension = file.extension.lowercase()
    var candidate = file.appFile()
    try {
        val modified = file.lastModified()
        return RandomAccessFile(file, "r").use { input ->
            if (input.readInt() != 0x504b0304) {
                if (!candidate) return null
                invalid(if (extension == "apkm") Problem.Encrypted else Problem.Damaged)
            }
            val source = input.source(tick)
            val entries = source.directory()
            val kind = format(entries.keys, extension) ?: if (candidate) invalid(Problem.MissingBase) else return null
            candidate = true
            // Inside an APK a name may be anything Android takes, and here it leads nowhere.
            if (kind != Format.Apk) checkFile(entries.keys.all { name ->
                '\\' !in name && ':' !in name && name.none { it.isISOControl() } && name.removeSuffix("/").split('/').none { it.isEmpty() || it == "." || it == ".." }
            })
            val apks = entries.values.filter { it.name.endsWith(".apk", true) }
            val hasSplits = kind == Format.Bundle && apks.any { it.name.startsWith("splits/") }
            var details: Pair<String?, ByteArray?>? = null
            fun Source.inspectPart(entry: Entry?, files: Map<String, Entry>): Part {
                val part = part(entry, files)
                if (part.manifest.split == null && details == null && (!hasSplits || part.name.startsWith("splits/"))) {
                    details = artwork(files, part.manifest, device.languages)
                }
                return part
            }
            val parts = if (kind == Format.Apk) listOf(source.inspectPart(null, entries)) else {
                checkFile(apks.size <= MAX_PARTS && apks.sumOf { it.size } <= 16L * 1024 * MB)
                for (name in listOf("manifest.json", "info.json")) entries[name]?.let { source.read(it, MANIFEST) }
                apks.map { entry ->
                    val apk = source.child(entry)
                    if (entry.method == 0) apk.inspectPart(entry, apk.directory())
                    else apk.scan { inspectPart(entry, directory()) }
                }
            }
            val selected = select(parts, device)
            val label = details?.first ?: selected.first().manifest.label
            val icon = details?.second ?: if (kind != Format.Apk) source.optional(entries["icon.png"], ICON) else null
            val obb = if (kind == Format.Apk) emptyList() else entries.keys.filter { it.endsWith(".obb", true) }.sorted()
            PackageFile(file, source.size, modified, kind, selected, label, icon, obb)
        }
    } catch (e: CancellationException) { throw e } catch (e: Exception) {
        if (!candidate) return null
        throw e as? Invalid ?: Invalid(Problem.Damaged)
    }
}

internal fun PackageFile.writeParts(tick: () -> Unit, progress: (Long) -> Unit, write: (Int, Long, (OutputStream) -> Unit) -> Unit) {
    RandomAccessFile(source, "r").use { input ->
        val contents = input.source(tick)
        checkFile(contents.size == length && source.lastModified() == modified)
        val entries = contents.directory()
        var done = 0L
        parts.forEachIndexed { i, part ->
            tick()
            val apk = if (format == Format.Apk) contents else {
                val entry = entries[part.name] ?: invalid()
                checkFile(entry.size == part.size && entry.crc == part.crc)
                contents.child(entry)
            }
            write(i, part.size) { output -> apk.copy(output, part.crc) { progress(done + it) } }
            done += part.size
        }
        checkFile(source.lastModified() == modified && input.length() == length)
    }
}

/** The only names Android looks for in the folder of an app, or null. */
internal fun obbName(entry: String, pkg: String): String? =
    entry.substringAfterLast('/').takeIf { Regex("(main|patch)\\.\\d{1,10}\\." + Regex.escape(pkg) + "\\.obb").matches(it) }

/** A game looks for its big files by name, so each appears there only when it is whole. */
internal fun copyExtras(source: File, names: List<String>, pkg: String, folder: File, tick: () -> Unit, progress: (Long, Long) -> Unit) {
    RandomAccessFile(source, "r").use { input ->
        val contents = input.source(tick)
        val entries = contents.directory()
        val wanted = names.map { (obbName(it, pkg) ?: invalid()) to (entries[it] ?: invalid()) }
        checkFile(wanted.distinctBy { it.first }.size == wanted.size)
        val total = wanted.sumOf { it.second.size }
        if (!folder.isDirectory && !folder.mkdirs()) invalid(Problem.Blocked)
        if (total > folder.usableSpace) invalid(Problem.Space)
        var done = 0L
        for ((name, entry) in wanted) {
            val part = File(folder, "$name.part")
            try {
                part.outputStream().use { out -> contents.child(entry).copy(out, entry.crc) { progress(done + it, total) } }
                if (!part.renameTo(File(folder, name))) invalid(Problem.Blocked)
            } finally { part.delete() }
            done += entry.size
        }
    }
}
