package icu.samoilov.archiver.install

import java.nio.ByteBuffer
import java.nio.ByteOrder

private fun ByteBuffer.short(at: Int) = getShort(at).toInt() and 65535
private fun ByteBuffer.byte(at: Int) = get(at).toInt() and 255

/** Both binary XML and resources.arsc use length-delimited chunks and the same string pool. */
private fun ByteBuffer.chunks(start: Int, end: Int = limit()) = sequence {
    var at = start
    while (at < end) {
        val size = getInt(at + 4)
        require(short(at + 2) in 8..size && size <= end - at)
        yield(at)
        at += size
    }
}

private class Strings(private val data: ByteBuffer, private val at: Int) {
    fun read(index: Int): String = with(data) {
        val size = getInt(at + 4)
        val offset = short(at + 2) + 4L * index
        require(index in 0 until getInt(at + 8) && offset + 4 <= size)
        val start = getInt(at + 20).toLong() + getInt(at + offset.toInt())
        require(start in 0 until size.toLong())
        var p = at + start.toInt()
        val utf8 = getInt(at + 16) and 256 != 0
        val bytes = if (utf8) {
            if (byte(p++) >= 128) p++
            val n = byte(p++)
            if (n < 128) n else (n and 127) * 256 + byte(p++)
        } else {
            val n = short(p)
            p += 2
            n * 2
        }
        require(bytes <= 4096 && bytes <= at + size - p)
        String(array(), p, bytes, if (utf8) Charsets.UTF_8 else Charsets.UTF_16LE)
    }
}

internal fun readManifest(bytes: ByteArray): Manifest = try {
    val xml = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    with(xml) {
        require(short(0) == 3 && getInt(4) == limit())
        val pool = Strings(xml, short(2))
        require(short(short(2)) == 1)
        var manifest: Manifest? = null
        var depth = 0
        var application = false
        var sdk = false
        for (at in chunks(short(2))) {
            if (short(at) == 0x103) { require(depth-- > 0); continue }
            if (short(at) != 0x102) continue
            depth++
            if (depth > 2) continue
            val tag = pool.read(getInt(at + 20))
            if (depth == 1) require(tag == "manifest" && manifest == null)
            if (tag != "manifest" && tag != "application" && tag != "uses-sdk") continue
            val first = at + 16 + short(at + 24)
            val stride = short(at + 26)
            val count = short(at + 28)
            require(stride >= 20 && count <= 512 && first + count.toLong() * stride <= at + getInt(at + 4))
            val attrs = (0 until count).map { first + it * stride }.associateBy { pool.read(getInt(it + 4)) }
            fun string(key: String) = attrs[key]?.takeIf { byte(it + 15) == 3 }?.let { pool.read(getInt(it + 16)) }
            fun value(key: String) = attrs[key]?.let { getInt(it + 16) } ?: 0
            fun ref(key: String) = if (attrs[key]?.let { byte(it + 15) } == 1) value(key) else 0
            when (tag) {
                "manifest" -> {
                    require(depth == 1)
                    val pkg = string("package") ?: invalid()
                    require(pkg.length in 1..255 && pkg.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_' || it == '.' })
                    val code = (value("versionCodeMajor").toLong() shl 32) or (value("versionCode").toLong() and 0xffffffffL)
                    manifest = Manifest(pkg, code, string("versionName"), 1, string("split")?.ifEmpty { null }, value("isFeatureSplit") != 0)
                }
                "uses-sdk" -> {
                    require(!sdk)
                    sdk = true
                    manifest = manifest!!.copy(sdk = string("minSdkVersion")?.let { it.toIntOrNull() ?: Int.MAX_VALUE } ?: value("minSdkVersion"))
                }
                "application" -> {
                    // A few system apps have two. Android goes by the first as well.
                    if (application) continue
                    application = true
                    manifest = manifest!!.copy(label = string("label"), labelId = ref("label"), iconId = ref("icon"))
                }
            }
        }
        require(depth == 0)
        manifest ?: invalid()
    }
} catch (_: RuntimeException) { invalid() }

/** Only simple strings and legacy raster icons. Never inflate layouts or drawables from another app. */
internal fun resource(table: ByteArray, id: Int, languages: List<String>, icon: Boolean): String? {
    if (id == 0) return null
    val data = ByteBuffer.wrap(table).order(ByteOrder.LITTLE_ENDIAN)
    return runCatching {
        with(data) {
            require(short(0) == 2 && getInt(4) == limit())
            val strings = Strings(data, short(2))
            var best: String? = null
            var rank = Int.MAX_VALUE
            for (pkg in chunks(short(2))) {
                if (short(pkg) != 0x200 || getInt(pkg + 8) != id ushr 24) continue
                for (at in chunks(pkg + short(pkg + 2), pkg + getInt(pkg + 4))) {
                    if (short(at) != 0x201 || byte(at + 8) != (id ushr 16 and 255)) continue
                    val index = id and 65535
                    val flags = byte(at + 9)
                    if (flags and 1 != 0 || index >= getInt(at + 12)) continue
                    val offsets = at + short(at + 2)
                    val offset = if (flags and 2 != 0) short(offsets + index * 2).takeUnless { it == 65535 }?.times(4) ?: continue
                        else getInt(offsets + index * 4).takeIf { it >= 0 } ?: continue
                    val entry = at + getInt(at + 16) + offset
                    val kind = short(entry + 2)
                    if (kind and 1 != 0) continue
                    val compact = kind and 8 != 0
                    if ((if (compact) kind ushr 8 else byte(entry + short(entry) + 3)) != 3) continue
                    val value = strings.read(getInt(entry + if (compact) 4 else short(entry) + 4))
                    val lang = String(table, at + 28, 2, Charsets.US_ASCII)
                    val score = if (icon) {
                        if (!value.startsWith("res/") || value.substringAfterLast('.') !in setOf("png", "webp", "jpg")) continue
                        kotlin.math.abs(short(at + 34) - 320)
                    } else languages.indexOf(lang).takeIf { it >= 0 } ?: if (short(at + 28) == 0) languages.size else continue
                    if (score < rank) { best = value; rank = score }
                }
            }
            best
        }
    }.getOrNull()
}
