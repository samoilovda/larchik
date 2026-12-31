package icu.samoilov.archiver.install

import java.io.File
import java.io.IOException
import java.util.Locale

internal val appExtensions = setOf("apk", "apks", "xapk", "apkm")
internal fun File.appFile() = extension.lowercase() in appExtensions

internal enum class Problem {
    Damaged, Encrypted, MissingBase, SeveralBases, Mixed, Processor, Android, Signature, Older,
    Space, Cancelled, Blocked, Failed, Interrupted,
}

internal class Invalid(val problem: Problem) : IOException()
internal fun invalid(problem: Problem = Problem.Damaged): Nothing = throw Invalid(problem)

internal enum class Format { Apk, Bundle, Flat, Xapk, Apkm }

internal fun format(names: Set<String>, extension: String): Format? {
    if ("AndroidManifest.xml" in names) return Format.Apk
    val apks = names.filter { it.endsWith(".apk", true) }
    return when {
        "toc.pb" in names || apks.any { it.startsWith("splits/") || it.startsWith("standalones/") } -> Format.Bundle
        "manifest.json" in names && (apks.isNotEmpty() || extension == "xapk") -> Format.Xapk
        "info.json" in names && apks.isNotEmpty() -> Format.Apkm
        apks.isEmpty() -> null
        extension == "apkm" -> Format.Apkm
        extension == "xapk" -> Format.Xapk
        extension == "apks" || "base.apk" in names || apks.any { it.startsWith("split_config.") } -> Format.Flat
        else -> null
    }
}

internal data class Device(val abis: List<String>, val density: Int, val languages: List<String>, val sdk: Int)
internal data class Manifest(
    val packageName: String, val code: Long, val version: String?, val sdk: Int, val split: String?,
    val feature: Boolean = false, val label: String? = null, val labelId: Int = 0, val iconId: Int = 0,
)
internal data class Part(val name: String, val size: Long, val crc: Long, val manifest: Manifest, val libraries: Set<String> = emptySet())

private val densities = mapOf("ldpi" to 120, "mdpi" to 160, "tvdpi" to 213, "hdpi" to 240, "xhdpi" to 320, "xxhdpi" to 480, "xxxhdpi" to 640)
private val architectures = setOf("armeabi", "armeabi-v7a", "arm64-v8a", "x86", "x86_64", "mips", "mips64", "riscv64")
private val language = Regex("([a-z]{2,3})(?:[-_+](?:r?[A-Z]{2}|[A-Z][a-z]{3}))*")
private val knownLanguages = Locale.getISOLanguages().toSet() + setOf("fil", "iw", "in", "ji")

private class Target(val part: Part) {
    private val split = part.manifest.split.orEmpty()
    private val marker = split.lastIndexOf("config.")
    private val config = when {
        part.manifest.feature -> ""
        marker == 0 || marker > 0 && split[marker - 1] == '.' -> split.substring(marker + 7)
        else -> ""
    }
    val module = if (marker > 0) split.take(marker - 1) else ""
    val abi = architectures.find { it.replace('-', '_') == config.replace('-', '_') }
    val density = densities[config] ?: config.takeIf { it.endsWith("dpi") }?.dropLast(3)?.toIntOrNull()?.takeIf { it in 1..10000 }
    val lang = language.matchEntire(config.removePrefix("b+"))?.groupValues?.get(1)?.takeIf { it in knownLanguages }
}

private fun String.modern() = when (this) { "iw" -> "he"; "in" -> "id"; "ji" -> "yi"; "tl" -> "fil"; else -> this }

internal fun select(parts: List<Part>, device: Device): List<Part> {
    // Standalones in a bundle are alternatives for old phones, never companions of splits.
    val splits = parts.filter { it.name.startsWith("splits/") }
    val pool = if (splits.isNotEmpty()) splits else parts
    val bases = pool.filter { it.manifest.split == null }
    val base = when (bases.size) {
        0 -> invalid(Problem.MissingBase)
        1 -> bases.single()
        else -> invalid(Problem.SeveralBases)
    }
    val app = base.manifest
    if (parts.any { it.manifest.packageName != app.packageName || it.manifest.code != app.code }) invalid(Problem.Mixed)
    if (pool.distinctBy { it.manifest.split }.size != pool.size) invalid(Problem.Damaged)
    val targets = pool.map(::Target)
    val groups = targets.groupBy { it.module }.values
    val requirements = groups.map { group -> group.mapNotNull { it.abi }.toSet() }.filter { it.isNotEmpty() } +
        targets.filter { it.abi == null && it.part.libraries.isNotEmpty() }.map { it.part.libraries }
    val abi = device.abis.firstOrNull { arch -> requirements.all { arch in it } }
    if (abi == null && requirements.isNotEmpty()) invalid(Problem.Processor)
    val languages = device.languages.map { it.substringBefore('-').modern() }.toSet()
    val chosen = groups.flatMap { group ->
        val dpi = group.mapNotNull { it.density }.minWithOrNull(compareBy<Int> { kotlin.math.abs(it - device.density) }.thenByDescending { it })
        group.filter { target ->
            (target.abi == null || target.abi == abi) && (target.density == null || target.density == dpi) &&
                (target.lang == null || languages.isEmpty() || target.lang.modern() in languages)
        }.map { it.part }
    }
    if (chosen.any { it.manifest.sdk > device.sdk }) invalid(Problem.Android)
    if (chosen.any { it.libraries.isNotEmpty() && abi !in it.libraries }) invalid(Problem.Processor)
    return chosen.sortedBy { when { it == base -> 0; it.manifest.feature -> 1; else -> 2 } }
}

internal fun acceptsSession(expected: Int, received: Int) = expected > 0 && expected == received

internal fun failure(message: String, fallback: Problem = Problem.Failed): Problem {
    val text = message.uppercase()
    return when {
        "VERSION_DOWNGRADE" in text || "DOWNGRADE DETECTED" in text -> Problem.Older
        "UPDATE_INCOMPATIBLE" in text || "SIGNATURES DO NOT MATCH" in text || "INCONSISTENT_CERTIFICATES" in text || "SIGNATURE MISMATCH" in text -> Problem.Signature
        "NO_MATCHING_ABIS" in text || "CPU_ABI_INCOMPATIBLE" in text -> Problem.Processor
        "OLDER_SDK" in text -> Problem.Android
        "INSUFFICIENT_STORAGE" in text || "NOT ENOUGH SPACE" in text || "ENOSPC" in text || "NO SPACE LEFT" in text -> Problem.Space
        "USER_RESTRICTED" in text || "VERIFICATION_FAILURE" in text || "BLOCKED" in text -> Problem.Blocked
        "INVALID_APK" in text || "PARSE_FAILED" in text || "MISSING_SPLIT" in text -> Problem.Damaged
        "ABORTED" in text || "CANCELED" in text || "CANCELLED" in text -> Problem.Cancelled
        else -> fallback
    }
}
