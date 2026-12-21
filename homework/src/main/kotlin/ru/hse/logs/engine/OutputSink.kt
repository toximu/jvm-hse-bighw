package ru.hse.logs.engine

import java.io.PrintStream
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class OutputException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

interface OutputSink {
    fun writeLines(lines: List<String>)
}

class StreamOutputSink(
    private val stream: PrintStream,
    private val lock: ReentrantLock = ReentrantLock(),
    private val name: String = "stdout",
) : OutputSink {

    override fun writeLines(lines: List<String>) {
        if (lines.isEmpty()) return
        val text = buildString {
            for (line in lines) {
                append(line)
                append('\n')
            }
        }
        lock.withLock {
            stream.print(text)
            stream.flush()
            if (stream.checkError()) {
                throw OutputException("Failed to write output to $name")
            }
        }
    }
}