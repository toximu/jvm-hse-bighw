package ru.hse.logs

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import ru.hse.logs.cli.buildDemoConfig
import ru.hse.logs.cli.parseCliOptions
import ru.hse.logs.cli.usageText
import ru.hse.logs.dsl.ConfigurationException
import ru.hse.logs.engine.LogPipeline
import ru.hse.logs.engine.OutputSink
import ru.hse.logs.engine.StreamOutputSink
import ru.hse.logs.source.WarningReporter
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    val exitCode = runCli(args)
    if (exitCode != 0) {
        exitProcess(exitCode)
    }
}

fun runCli(
    args: Array<String>,
    env: Map<String, String> = System.getenv(),
    stdoutLock: ReentrantLock = ReentrantLock(),
    stderrLock: ReentrantLock = ReentrantLock(),
    stdout: OutputSink = StreamOutputSink(System.out, lock = stdoutLock, name = "stdout"),
    stderr: OutputSink = StreamOutputSink(System.err, lock = stderrLock, name = "stderr"),
    warnings: WarningReporter = WarningReporter { message ->
        stderrLock.withLock { System.err.println(message) }
    },
    printlnOut: (String) -> Unit = { println(it) },
    printlnErr: (String) -> Unit = { message ->
        stderrLock.withLock { System.err.println(message) }
    },
): Int {
    val options = try {
        parseCliOptions(args, env)
    } catch (e: IllegalArgumentException) {
        printlnErr("Ошибка параметров запуска: ${e.message}")
        return 2
    }

    if (options.help) {
        printlnOut(usageText())
        return 0
    }

    val config = try {
        buildDemoConfig(options)
    } catch (e: ConfigurationException) {
        printlnErr("Ошибка конфигурации:\n${e.message}")
        return 2
    }

    val pipeline = LogPipeline(
        config = config,
        stdout = stdout,
        stderr = stderr,
        warnings = warnings,
    )

    val activeJob = AtomicReference<Job?>(null)
    val finished = CountDownLatch(1)
    val shutdownHook = Thread({
        activeJob.get()?.cancel(CancellationException("Interrupted by Ctrl+C"))
        finished.await(5, TimeUnit.SECONDS)
    }, "logs-shutdown-hook")

    Runtime.getRuntime().addShutdownHook(shutdownHook)
    return try {
        runBlocking {
            val job = launch {
                pipeline.run()
            }
            activeJob.set(job)
            job.join()
        }
        0
    } catch (_: CancellationException) {
        130
    } catch (e: Throwable) {
        val causeSuffix = e.cause?.message?.let { " (причина: $it)" } ?: ""
        printlnErr("Аварийное завершение: ${e.message}$causeSuffix")
        1
    } finally {
        finished.countDown()
        runCatching { Runtime.getRuntime().removeShutdownHook(shutdownHook) }
    }
}