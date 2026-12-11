package ru.hse.logs.engine

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Semaphore
import ru.hse.logs.dsl.ReportConfig
import ru.hse.logs.dsl.ReportDestination
import ru.hse.logs.dsl.ReportsConfig
import ru.hse.logs.dsl.sameFile
import java.io.BufferedWriter
import java.io.Closeable
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

internal data class SnapshotRequest(
    val report: ReportConfig,
    val completed: CompletableDeferred<Unit> = CompletableDeferred(),
)

internal data class ReportPayload(
    val destination: ReportDestination,
    val lines: List<String>,
)

internal class BoundedReportBus(capacity: Int) {
    private val queue = Channel<ReportPayload>(capacity)
    private val available = Semaphore(capacity)

    suspend fun awaitCapacity() {
        available.acquire()
        available.release()
    }

    suspend fun send(buildPayload: () -> ReportPayload) {
        available.acquire()
        try {
            check(queue.trySend(buildPayload()).isSuccess)
        } catch (failure: Throwable) {
            available.release()
            throw failure
        }
    }

    suspend fun drainTo(consume: suspend (ReportPayload) -> Unit) {
        for (payload in queue) {
            try {
                consume(payload)
            } finally {
                available.release()
            }
        }
    }

    fun close() {
        queue.close()
    }
}

internal class FileOutputSink(
    private val path: Path,
) : OutputSink, Closeable {
    private val writer: BufferedWriter = try {
        path.parent?.let { Files.createDirectories(it) }
        Files.newBufferedWriter(
            path,
            Charsets.UTF_8,
            StandardOpenOption.CREATE,
            StandardOpenOption.TRUNCATE_EXISTING,
            StandardOpenOption.WRITE,
        )
    } catch (e: IOException) {
        throw OutputException("Failed to open report file '$path': ${e.message}", e)
    }

    override fun writeLines(lines: List<String>) {
        if (lines.isEmpty()) return
        try {
            for (line in lines) {
                writer.write(line)
                writer.newLine()
            }
            writer.flush()
        } catch (e: IOException) {
            throw OutputException("Failed to write report file '$path': ${e.message}", e)
        }
    }

    override fun close() {
        writer.close()
    }
}

internal class ReportDestinations(
    reports: ReportsConfig,
    private val stdout: OutputSink,
    private val stderr: OutputSink,
) : Closeable {

    private val fileSinks = LinkedHashMap<Path, FileOutputSink>()

    init {
        try {
            for (report in reports.reports) {
                val destination = report.destination as? ReportDestination.File ?: continue
                val path = Path.of(destination.path).toAbsolutePath().normalize()
                if (path !in fileSinks) {
                    val existing = fileSinks.entries.firstOrNull { (openedPath, _) ->
                        sameFile(openedPath, path)
                    }?.value
                    fileSinks[path] = existing ?: FileOutputSink(path)
                }
            }
        } catch (failure: Throwable) {
            runCatching { close() }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
    }

    fun write(payload: ReportPayload) {
        val sink = when (val dest = payload.destination) {
            ReportDestination.Stdout -> stdout
            ReportDestination.Stderr -> stderr
            is ReportDestination.File -> {
                val normalized = Path.of(dest.path).toAbsolutePath().normalize()
                fileSinks.getValue(normalized)
            }
        }
        sink.writeLines(payload.lines)
    }

    override fun close() {
        var firstError: Throwable? = null
        for (sink in fileSinks.values.toSet()) {
            try {
                sink.close()
            } catch (e: Throwable) {
                if (firstError == null) firstError = e else firstError.addSuppressed(e)
            }
        }
        if (firstError != null) throw firstError
    }
}