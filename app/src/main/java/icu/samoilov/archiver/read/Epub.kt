package icu.samoilov.archiver.read

import java.security.MessageDigest

private fun toc(root: Node, path: String): List<Chapter> {
    val nav = root.all("nav").firstOrNull { "toc" in it["type"].split(' ') || it["role"] == "doc-toc" }
        ?: root.first("nav") ?: root.first("navmap") ?: return emptyList()
    val chapters = mutableListOf<Chapter>()
    fun visit(n: Node, depth: Int) {
        checkRead()
        val href = when (n.name) {
            "a" -> n["href"]
            "navpoint" -> n.child("content")?.get("src")
            else -> null
        }
        if (href != null) {
            val label = (n.child("navlabel") ?: n).text().trim()
            link(path, href)?.let { chapters.add(Chapter(label, maxOf(0, depth - 1), it)) }
        }
        val level = if (n.name == "ol" || n.name == "navpoint") depth + 1 else depth
        for (child in n.children) visit(child, level)
    }
    visit(nav, if (nav.name == "navmap") 1 else 0)
    return chapters
}

private fun Store.fonts(opf: Node, id: String): Map<String, ByteArray> {
    if ("META-INF/encryption.xml" !in names) return emptyMap()
    val locks = xml("META-INF/encryption.xml")
    val keys = mutableMapOf<String, ByteArray>()
    fun drm(): Nothing = throw ReadError(Reason.DRM)
    for (lock in locks.all("encrypteddata")) {
        val ref = lock.first("cipherreference")?.get("uri") ?: drm()
        val path = resolve("", ref) ?: drm()
        if (mime(path)?.startsWith("font/") != true) drm()
        keys[path] = when (lock.first("encryptionmethod")?.get("algorithm")) {
            "http://www.idpf.org/2008/embedding" -> {
                if (id.isBlank()) drm()
                MessageDigest.getInstance("SHA-1").digest(id.filterNot { it.isWhitespace() }.toByteArray())
            }
            "http://ns.adobe.com/pdf/enc#RC" -> {
                val uuid = opf.all("identifier").map { it.text().trim().substringAfterLast(':').replace("-", "") }
                    .firstOrNull { it.matches(Regex("[a-fA-F0-9]{32}")) } ?: drm()
                ByteArray(16) { uuid.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
            }
            else -> drm()
        }
    }
    if (keys.isEmpty()) drm()
    return keys
}

internal fun Store.epub(): Book {
    val container = xml("META-INF/container.xml")
    val file = container.first("rootfile")?.get("full-path") ?: broken()
    val path = resolve("", file) ?: broken()
    val opf = xml(path).first("package") ?: broken()
    val metadata = opf.child("metadata") ?: broken()
    val meta = metadata.all("meta").toList()
    val spine = opf.child("spine") ?: broken()
    if (meta.any { it["property"] == "rendition:layout" && it.text().trim() == "pre-paginated" ||
            it["name"] == "fixed-layout" && it["content"] == "true" } ||
        spine.all("itemref").any { "layout-pre-paginated" in it["properties"] })
        throw ReadError(Reason.FIXED)
    val id = metadata.all("identifier").firstOrNull { it["id"] == opf["unique-identifier"] }?.text()
        ?: metadata.first("identifier")?.text().orEmpty()
    val keys = fonts(metadata, id)
    val manifest = opf.child("manifest") ?: broken()
    val items = manifest.all("item").associateBy { it["id"] }
    fun target(n: Node?) = n?.let { resolve(path, it["href"]) }
    val pages = spine.all("itemref").map { target(items[it["idref"]]) ?: broken() }.distinct().toList()
    if (pages.isEmpty()) broken()
    val parts = pages.map { Part(address(it), size(it)) }
    fun Node.has(key: String) = key in this["properties"].split(' ')
    val coverId = meta.firstOrNull { it["name"] == "cover" }?.get("content")
    val cover = target(items.values.firstOrNull { it.has("cover-image") } ?: items[coverId])?.let { address(it) }
    val nav = target(items.values.firstOrNull { it.has("nav") })
    val ncx = target(items[spine["toc"]] ?: items.values.firstOrNull { it["media-type"] == "application/x-dtbncx+xml" })
    val outline = listOfNotNull(nav, ncx).asSequence().filter { it in names }
        .map { toc(xml(it, it == nav), it) }.firstOrNull { it.isNotEmpty() }.orEmpty()
        .groupBy { it.address.substringBefore('#') }
    val chapters = parts.flatMap { part ->
        checkRead()
        outline[part.address] ?: listOf(Chapter(resolve("", part.address, true)!!.substringAfterLast('/'), 0, part.address))
    }
    fun file(name: String): Pair<String, ByteArray>? {
        if (name !in names) return null
        if (mime(name) == "text/css") return "text/css" to css(String(bytes(name), Charsets.UTF_8), name).toByteArray()
        val result = resource(name) ?: return null
        val key = keys[name] ?: return result
        val data = result.second
        for (i in 0 until minOf(data.size, if (key.size == 16) 1024 else 1040))
            data[i] = (data[i].toInt() xor key[i % key.size].toInt()).toByte()
        return result
    }
    val allowed = pages.toSet()
    return Book(this, metadata.first("title")?.text()?.trim() ?: title,
        metadata.all("creator").joinToString(", ") { it.text().trim() }, chapters, parts, cover, ::file) {
        if (it !in allowed) broken()
        clean(xml(it, true), it)
    }
}
