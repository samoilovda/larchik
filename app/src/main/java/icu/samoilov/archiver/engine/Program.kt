package icu.samoilov.archiver.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.Reader

/** Runs a program that came with the app. Cancelling the coroutine kills it. */
class Program(private val binary: File, private val folder: File) {
    class Exit(val code: Int, val errors: String)

    /** @param onText gets each piece of output with the character that ended it: a line end, or \b and \r where 7zz redraws. */
    suspend fun run(args: List<String>, input: String = "", environment: Map<String, String> = emptyMap(), onText: (String, Char) -> Unit): Exit = coroutineScope {
        withContext(Dispatchers.IO) {
            val process = ProcessBuilder(listOf(binary.path) + args).directory(folder).apply { environment().putAll(environment) }.start()
            // Reading blocks and does not notice a cancel, so something else has to stop the program.
            val stopper = launch { try { awaitCancellation() } finally { process.destroyForcibly() } }
            try {
                // Killing the program breaks this reading too, and its exception would win over the cancel.
                val errors = async { try { process.errorStream.bufferedReader().readText() } catch (_: IOException) { "" } }
                // A program that does not care for its input may be gone before it is written.
                // Written beside the reading: a program that answers before it has read everything would wait for us, and we for it.
                launch { try { process.outputStream.use { it.write(input.toByteArray()) } } catch (_: IOException) {} }
                try {
                    read(process.inputStream.bufferedReader(), onText)
                } catch (e: IOException) {
                    // Killing the program breaks the reading: a cancel, not an error.
                    currentCoroutineContext().ensureActive()
                    throw e
                }
                val code = process.waitFor()
                currentCoroutineContext().ensureActive()
                Exit(code, errors.await())
            } finally {
                stopper.cancel()
                process.destroyForcibly()
            }
        }
    }

    private fun read(output: Reader, onText: (String, Char) -> Unit) {
        val text = StringBuilder()
        while (true) {
            val c = output.read()
            if (c < 0) return
            when (val char = c.toChar()) {
                '\b', '\r', '\n' -> { onText(text.toString(), char); text.clear() }
                else -> text.append(char)
            }
        }
    }
}
