package icu.samoilov.archiver.engine

import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * Deletes a folder with all there is in it. A link goes as a link: deleteRecursively of Kotlin would go through it and
 * delete what it leads to. What cannot be deleted stays, and the answer is false then.
 */
internal fun File.sweep(): Boolean {
    var clean = true
    fun gone(path: Path): FileVisitResult {
        try { Files.deleteIfExists(path) } catch (_: IOException) { clean = false } catch (_: SecurityException) { clean = false }
        return FileVisitResult.CONTINUE
    }
    try {
        Files.walkFileTree(toPath(), object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes) = gone(file)
            override fun visitFileFailed(file: Path, e: IOException) = gone(file)
            override fun postVisitDirectory(dir: Path, e: IOException?) = gone(dir)
        })
    } catch (_: IOException) { clean = false } catch (_: SecurityException) { clean = false }
    return clean
}
