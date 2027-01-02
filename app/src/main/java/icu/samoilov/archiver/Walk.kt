package icu.samoilov.archiver

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

internal suspend fun walk(root: File, failed: (File) -> Unit, visit: (File, BasicFileAttributes) -> Boolean) {
    val context = currentCoroutineContext()
    Files.walkFileTree(root.toPath(), object : SimpleFileVisitor<Path>() {
        override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
            context.ensureActive()
            return if (visit(dir.toFile(), attrs)) FileVisitResult.CONTINUE else FileVisitResult.SKIP_SUBTREE
        }

        override fun visitFile(path: Path, attrs: BasicFileAttributes): FileVisitResult {
            context.ensureActive()
            if (attrs.isRegularFile) visit(path.toFile(), attrs)
            return FileVisitResult.CONTINUE
        }

        override fun visitFileFailed(path: Path, error: IOException): FileVisitResult {
            context.ensureActive()
            failed(path.toFile())
            return FileVisitResult.CONTINUE
        }

        override fun postVisitDirectory(dir: Path, error: IOException?): FileVisitResult {
            if (error != null) failed(dir.toFile())
            return FileVisitResult.CONTINUE
        }
    })
}

