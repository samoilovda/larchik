package icu.samoilov.archiver

import android.app.Application
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.media.ExifInterface
import android.os.Build
import icu.samoilov.archiver.Xray.Inside
import icu.samoilov.archiver.Xray.Kind
import icu.samoilov.archiver.engine.Archive
import icu.samoilov.archiver.engine.Docs
import icu.samoilov.archiver.engine.PasswordNeeded
import icu.samoilov.archiver.install.installed
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.ZipFile

/** Who signed a package: the sums of their certificates, the oldest first. */
internal fun signers(info: PackageInfo?) = info?.signingInfo?.let { if (it.hasMultipleSigners()) it.apkContentsSigners else it.signingCertificateHistory }.orEmpty()
    .map { MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).joinToString("") { b -> "%02x".format(b) } }

/** Everything [Xray] finds, in words. */
internal class Look(private val app: Application, private val docs: Docs, private val inspect: suspend (File, suspend (Archive) -> Unit) -> Unit) {
    /** @property warn worth a second look before the file is opened or sent */
    class Row(val name: String, val text: String, val warn: Boolean = false)
    class Report(val kind: Kind, val rows: List<Row>, val entropy: FloatArray, val sealed: Boolean)

    private fun words(id: Int, vararg args: Any) = app.getString(id, *args)

    suspend fun at(file: File): Report = withContext(Dispatchers.IO) {
        val context = currentCoroutineContext()
        val check = { context.ensureActive() }
        val rows = mutableListOf<Row>()
        fun row(name: Int, text: String) { rows += Row(words(name), text) }
        fun warn(name: Int, text: String) { rows += Row(words(name), text, true) }
        val (head, entropy) = RandomAccessFile(file, "r").use { input ->
            ByteArray(minOf(4096, input.length()).toInt()).also(input::readFully) to Xray.entropy(input, check = check)
        }
        var kind = Xray.kind(head)
        val zip = if (kind == Kind.Zip) try { ZipFile(file) } catch (_: IOException) { null } catch (_: IllegalArgumentException) { null } else null
        zip.use {
            if (zip != null) {
                val names = zip.entries().asSequence().onEach { check() }.map { it.name }.toHashSet()
                kind = Xray.zipKind(names, zip.getEntry("mimetype")?.takeIf { it.size in 1..200 }?.let { entry -> zip.getInputStream(entry).use { input -> ByteArray(200).let { String(it, 0, input.read(it).coerceAtLeast(0)) } } })
            }
            Xray.trick(file.name)?.let { warn(R.string.xray_name, words(if (it == Xray.Trick.Turned) R.string.xray_turned else R.string.xray_double)) }
            if (Xray.lies(file.name, kind)) warn(R.string.xray_name, words(R.string.xray_lies, kind.label))
            if (kind.runs) warn(R.string.xray_runs, words(R.string.xray_runs_text))
            Xray.machine(head)?.let { row(R.string.xray_machine, it) }
            when (kind) {
                Kind.Pdf -> pdf(file, check, ::row, ::warn)
                Kind.Apk -> apk(file, zip, ::row, ::warn)
                Kind.Word, Kind.Excel, Kind.Slides, Kind.Open -> if (zip != null) inside(Xray.office(zip), ::warn)
                Kind.Ole -> inside(file.inputStream().use { Xray.ole(it, check) }, ::warn)
                Kind.Jpeg, Kind.Heif, Kind.Png, Kind.Webp -> photo(file, ::row, ::warn)
                else -> Unit
            }
            if (kind == Kind.Zip || kind == Kind.Seven || kind == Kind.Rar || kind == Kind.Tar || kind == Kind.Gzip || kind == Kind.Bzip || kind == Kind.Xz || kind == Kind.Zstd) archive(file, ::row, ::warn)
        }
        Report(kind, rows.sortedByDescending { it.warn }, entropy, kind == Kind.Unknown && entropy.isNotEmpty() && file.length() > 64 * 1024 && entropy.min() > 7.9f)
    }

    private fun inside(found: Set<Inside>, warn: (Int, String) -> Unit) {
        for (what in found) warn(R.string.xray_inside, words(when (what) {
            Inside.Script -> R.string.xray_script; Inside.Opens -> R.string.xray_opens; Inside.Launch -> R.string.xray_launch; Inside.Attached -> R.string.xray_attached
            Inside.Form -> R.string.xray_form; Inside.Encrypted -> R.string.xray_locked; Inside.Macros -> R.string.xray_macros; Inside.Remote -> R.string.xray_remote; Inside.Embedded -> R.string.xray_embedded
        }))
    }

    private suspend fun pdf(file: File, check: () -> Unit, row: (Int, String) -> Unit, warn: (Int, String) -> Unit) {
        val found = file.inputStream().use { Xray.pdf(it, check) }.toMutableSet()
        var all = RandomAccessFile(file, "r").use { Xray.packedPdf(it, found, check = check) }
        try {
            val info = docs.info(file)
            row(R.string.xray_pages, info.pages.size.toString())
            if (info.signed) row(R.string.xray_signature, words(R.string.xray_signed_pdf))
            if (!info.attachments) found -= Inside.Attached else found += Inside.Attached
        } catch (e: CancellationException) { throw e } catch (_: PasswordNeeded) { found += Inside.Encrypted } catch (_: Exception) { all = false; warn(R.string.xray_inside, words(R.string.xray_broken)) }
        // An outline that opens at a page, and a form, are in every second document.
        found -= Inside.Form
        if (Inside.Script !in found && Inside.Launch !in found) found -= Inside.Opens
        inside(found, warn)
        if (Inside.Script !in found && Inside.Launch !in found) row(R.string.xray_inside, words(if (all && Inside.Encrypted !in found) R.string.xray_no_script else R.string.xray_not_all))
    }

    private fun apk(file: File, zip: ZipFile?, row: (Int, String) -> Unit, warn: (Int, String) -> Unit) {
        val packages = app.packageManager
        val about = packages.getPackageArchiveInfo(file.path, PackageManager.GET_PERMISSIONS or PackageManager.GET_SIGNING_CERTIFICATES)
        if (about == null) { warn(R.string.xray_inside, words(R.string.xray_broken)); return }
        about.applicationInfo?.let {
            it.sourceDir = file.path
            it.publicSourceDir = file.path
            runCatching { packages.getApplicationLabel(it).toString() }.getOrNull()?.let { label -> row(R.string.xray_app, label) }
            row(R.string.xray_android, words(R.string.xray_sdk, it.minSdkVersion, it.targetSdkVersion))
        }
        row(R.string.xray_package, about.packageName)
        row(R.string.xray_version, "${about.versionName} (${about.longVersionCode})")
        val kinds = zip?.entries()?.asSequence()?.mapNotNull { it.name.takeIf { name -> name.startsWith("lib/") }?.split('/')?.getOrNull(1) }?.distinct()?.toList().orEmpty()
        if (kinds.isNotEmpty()) {
            val text = kinds.joinToString()
            if (kinds.any { it in Build.SUPPORTED_ABIS }) row(R.string.xray_machine, text) else warn(R.string.xray_machine, words(R.string.xray_not_here, text))
        }
        val own = signers(about)
        if (own.isNotEmpty()) row(R.string.xray_signature, own.last())
        val old = app.installed(about.packageName)
        if (old != null) {
            row(R.string.xray_installed, "${old.versionName} (${old.longVersionCode})")
            val theirs = signers(runCatching { packages.getPackageInfo(about.packageName, PackageManager.GET_SIGNING_CERTIFICATES) }.getOrNull())
            if (own.isNotEmpty() && theirs.isNotEmpty() && own.none { it in theirs }) warn(R.string.xray_signature, words(R.string.xray_other_signer))
        }
        val asked = about.requestedPermissions.orEmpty().toList()
        val strong = asked.mapNotNull { name ->
            val info = runCatching { packages.getPermissionInfo(name, 0) }.getOrNull() ?: return@mapNotNull null
            if (info.protection == PermissionInfo.PROTECTION_DANGEROUS || name in special) info.loadLabel(packages).toString() else null
        }.distinct()
        if (strong.isNotEmpty()) row(R.string.xray_permissions, strong.joinToString("\n") { "• $it" })
        row(R.string.xray_permissions, words(R.string.xray_asked, asked.size))
    }

    private fun photo(file: File, row: (Int, String) -> Unit, warn: (Int, String) -> Unit) {
        val exif = try { ExifInterface(file.path) } catch (_: IOException) { return } catch (_: RuntimeException) { return }
        fun tag(name: String) = exif.getAttribute(name)?.trim()?.takeIf { it.isNotEmpty() }
        val at = FloatArray(2)
        if (exif.getLatLong(at)) warn(R.string.xray_place, "%.5f, %.5f".format(java.util.Locale.ROOT, at[0], at[1]))
        listOfNotNull(tag(ExifInterface.TAG_MAKE), tag(ExifInterface.TAG_MODEL)).distinct().joinToString(" ").takeIf { it.isNotEmpty() }?.let { row(R.string.xray_camera, it) }
        (tag(ExifInterface.TAG_DATETIME_ORIGINAL) ?: tag(ExifInterface.TAG_DATETIME))?.let { row(R.string.xray_taken, it) }
        tag(ExifInterface.TAG_SOFTWARE)?.let { row(R.string.xray_software, it) }
        listOfNotNull(tag(ExifInterface.TAG_ARTIST), tag(ExifInterface.TAG_COPYRIGHT), tag(ExifInterface.TAG_IMAGE_DESCRIPTION), tag(ExifInterface.TAG_USER_COMMENT)).distinct().joinToString(" · ").takeIf { it.any(Char::isLetterOrDigit) }?.let { row(R.string.xray_comment, it.take(500)) }
    }

    private suspend fun archive(file: File, row: (Int, String) -> Unit, warn: (Int, String) -> Unit) {
        try {
            inspect(file) { open ->
                val files = open.entries.filter { !it.isFolder }
                val size = files.sumOf { it.size ?: 0 }
                row(R.string.xray_content, words(R.string.xray_files, files.size, Storage.size(app, size)))
                val ratio = size / file.length().coerceAtLeast(1)
                if (ratio > 200 && size > 1L shl 30) warn(R.string.xray_inside, words(R.string.xray_bomb, ratio))
                if (open.damaged) warn(R.string.xray_inside, words(R.string.xray_broken))
                val locked = files.count { it.encrypted }
                if (locked > 0) row(R.string.xray_password, words(R.string.xray_locked_files, locked))
                val out = files.filter { it.path.startsWith('/') || it.path.split('/', '\\').any { part -> part == ".." } }
                if (out.isNotEmpty()) warn(R.string.xray_inside, words(R.string.xray_outside, out.first().path))
                val tricks = files.filter { Xray.trick(it.path) != null }
                if (tricks.isNotEmpty()) warn(R.string.xray_inside, words(R.string.xray_tricks, tricks.first().path.substringAfterLast('/')))
                else files.filter { Xray.runs(it.path) }.takeIf { it.isNotEmpty() }?.let { warn(R.string.xray_inside, words(R.string.xray_programs, it.take(5).joinToString { entry -> entry.path.substringAfterLast('/') })) }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: PasswordNeeded) { row(R.string.xray_password, words(R.string.xray_names_locked)) }
        catch (_: Exception) { warn(R.string.xray_inside, words(R.string.xray_broken)) }
    }

    companion object {
        /** Given on a screen of their own, and stronger than most. */
        private val special = setOf("android.permission.SYSTEM_ALERT_WINDOW", "android.permission.MANAGE_EXTERNAL_STORAGE", "android.permission.REQUEST_INSTALL_PACKAGES", "android.permission.QUERY_ALL_PACKAGES",
            "android.permission.PACKAGE_USAGE_STATS", "android.permission.WRITE_SETTINGS", "android.permission.INTERNET", "android.permission.RECEIVE_BOOT_COMPLETED")

        /** All the sums in one reading. */
        suspend fun sums(file: File, progress: (Float) -> Unit): List<Pair<String, String>> = withContext(Dispatchers.IO) {
            val digests = listOf("MD5", "SHA-1", "SHA-256").map { it to MessageDigest.getInstance(it) }
            val crc = CRC32()
            val size = file.length().coerceAtLeast(1)
            var done = 0L
            file.inputStream().use { input ->
                val buffer = ByteArray(1 shl 20)
                while (true) {
                    ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    digests.forEach { it.second.update(buffer, 0, count) }
                    crc.update(buffer, 0, count)
                    done += count
                    progress(done.toFloat() / size)
                }
            }
            listOf("CRC32" to "%08x".format(crc.value)) + digests.map { (name, digest) -> name to digest.digest().joinToString("") { "%02x".format(it) } }
        }
    }
}
