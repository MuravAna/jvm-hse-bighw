package ru.hse.logs

import java.io.Closeable
import java.io.IOException
import java.io.OutputStream
import java.io.PrintStream
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject

internal class Output(
    private val stdout: OutputStream,
    private val stderr: OutputStream,
) : Closeable {
    private val files = linkedMapOf<ReportFile, OutputStream>()
    private val slot = Mutex()

    fun open(destinations: List<Destination>) {
        for (destination in destinations.filterIsInstance<ReportFile>().distinct()) {
            try {
                destination.path.parent?.let { Files.createDirectories(it) }
                files[destination] = Files.newOutputStream(destination.path)
            } catch (failure: IOException) {
                throw IOException("Не удалось открыть файл отчётов '${destination.path}'", failure)
            }
        }
    }

    suspend fun awaitAvailability() {
        slot.withLock { }
    }

    suspend fun line(destination: Destination, text: String) {
        slot.withLock { write(destination, text) }
    }

    suspend fun snapshot(destination: Destination, build: () -> JsonObject?) {
        slot.withLock {
            build()?.let { write(destination, it.toString()) }
        }
    }

    private suspend fun write(destination: Destination, text: String) = runInterruptible(Dispatchers.IO) {
        val stream = when (destination) {
            Stdout -> stdout
            Stderr -> stderr
            is ReportFile -> files.getValue(destination)
        }
        try {
            stream.write((text + '\n').toByteArray(Charsets.UTF_8))
            stream.flush()
            if (stream is PrintStream && stream.checkError()) throw IOException("Ошибка потока вывода")
        } catch (failure: IOException) {
            val label = when (destination) {
                Stdout -> "stdout"
                Stderr -> "stderr"
                is ReportFile -> "файл '${destination.path}'"
            }
            throw IOException("Ошибка записи в $label", failure)
        }
    }

    override fun close() {
        var firstFailure: IOException? = null
        for ((file, stream) in files) {
            try {
                stream.close()
            } catch (failure: IOException) {
                val error = IOException("Не удалось закрыть файл отчётов '${file.path}'", failure)
                val first = firstFailure
                if (first == null) firstFailure = error else first.addSuppressed(error)
            }
        }
        firstFailure?.let { throw it }
    }
}

internal fun tsv(text: String): String = buildString {
    for (char in text) {
        when (char) {
            '\\' -> append("\\\\")
            '\t' -> append("\\t")
            '\r' -> append("\\r")
            '\n' -> append("\\n")
            else -> append(char)
        }
    }
}
