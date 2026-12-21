package ru.hse.logs.source

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import ru.hse.logs.dsl.FileMode
import ru.hse.logs.dsl.FileSourceConfig
import ru.hse.logs.dsl.InvalidPolicy
import ru.hse.logs.model.LogRecord
import ru.hse.logs.model.RecordParseException
import ru.hse.logs.model.RecordParser
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

class FileLogSource(
    private val config: FileSourceConfig,
    private val followPollInterval: Duration = 50.milliseconds,
    private val warnings: WarningReporter = WarningReporter.STDERR,
) : LogSource {

    override val name: String get() = config.name

    override suspend fun read(emit: suspend (LogRecord) -> Unit) = withContext(Dispatchers.IO) {
        val path = Path.of(config.path)
        when (config.mode) {
            FileMode.ONCE -> readOnce(path, emit)
            FileMode.FOLLOW -> readFollow(path, emit)
        }
    }

    private suspend fun readOnce(path: Path, emit: suspend (LogRecord) -> Unit) {
        val reader = try {
            Files.newBufferedReader(path, Charsets.UTF_8)
        } catch (e: IOException) {
            throw SourceException(
                sourceName = config.name,
                message = "Source '${config.name}': failed to open file '${config.path}': ${e.message}",
                cause = e,
            )
        }

        try {
            var lineNumber = 0L
            var recordNumber = 0L
            while (true) {
                currentCoroutineContext().ensureActive()
                val line = try {
                    reader.readLine()
                } catch (e: IOException) {
                    throw SourceException(
                        sourceName = config.name,
                        message = "Source '${config.name}': failed to read file '${config.path}' at line ${lineNumber + 1}: ${e.message}",
                        cause = e,
                    )
                } ?: break

                lineNumber++
                val record = parseLineWithPolicy(line, lineNumber, recordNumber + 1)
                if (record != null) {
                    recordNumber++
                    emit(record)
                }
            }
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                runCatching { reader.close() }
            }
        }
    }

    private suspend fun readFollow(path: Path, emit: suspend (LogRecord) -> Unit) {
        val channel = try {
            if (Files.isDirectory(path)) {
                throw IOException("Path is a directory: $path")
            }
            FileChannel.open(path, StandardOpenOption.READ)
        } catch (e: IOException) {
            throw SourceException(
                sourceName = config.name,
                message = "Source '${config.name}': failed to open file '${config.path}': ${e.message}",
                cause = e,
            )
        }

        try {
            val readBuffer = ByteBuffer.allocate(8192)
            val lineBytes = ByteArrayOutputStream()
            var lineNumber = 0L
            var recordNumber = 0L

            while (true) {
                currentCoroutineContext().ensureActive()
                readBuffer.clear()
                val bytesRead = try {
                    channel.read(readBuffer)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: IOException) {
                    throw SourceException(
                        sourceName = config.name,
                        message = "Source '${config.name}': failed to read file '${config.path}': ${e.message}",
                        cause = e,
                    )
                }

                if (bytesRead <= 0) {
                    delay(followPollInterval)
                    continue
                }

                val array = readBuffer.array()
                var segmentStart = 0
                for (i in 0 until bytesRead) {
                    if (array[i] == '\n'.code.toByte()) {
                        lineBytes.write(array, segmentStart, i - segmentStart)
                        val line = lineBytes.toByteArray()
                            .toString(Charsets.UTF_8)
                            .removeSuffix("\r")
                        lineBytes.reset()
                        segmentStart = i + 1

                        lineNumber++
                        val record = parseLineWithPolicy(line, lineNumber, recordNumber + 1)
                        if (record != null) {
                            recordNumber++
                            emit(record)
                        }
                    }
                }
                if (segmentStart < bytesRead) {
                    lineBytes.write(array, segmentStart, bytesRead - segmentStart)
                }
            }
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                runCatching { channel.close() }
            }
        }
    }

    private fun parseLineWithPolicy(line: String, lineNumber: Long, nextRecordNumber: Long): LogRecord? {
        return try {
            RecordParser.parseLine(
                line = line,
                sourceName = config.name,
                recordNumber = nextRecordNumber,
                lineNumber = lineNumber,
            )
        } catch (e: RecordParseException) {
            when (config.invalid) {
                InvalidPolicy.FAIL -> throw SourceException(
                    sourceName = config.name,
                    message = "Source '${config.name}', line $lineNumber: ${e.message}",
                    cause = e,
                )
                InvalidPolicy.SKIP -> {
                    warnings.warn(
                        "WARNING [source=${config.name}, line=$lineNumber]: skipped invalid record (${e.message})"
                    )
                    null
                }
            }
        }
    }
}