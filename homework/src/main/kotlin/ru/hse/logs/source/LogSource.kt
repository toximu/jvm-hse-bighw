package ru.hse.logs.source

import ru.hse.logs.model.LogRecord

fun interface WarningReporter {
    fun warn(message: String)

    companion object {
        val STDERR: WarningReporter = WarningReporter { message ->
            synchronized(System.err) {
                System.err.println(message)
            }
        }
    }
}

class SourceException(
    val sourceName: String,
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

interface LogSource {
    val name: String
    suspend fun read(emit: suspend (LogRecord) -> Unit)
}