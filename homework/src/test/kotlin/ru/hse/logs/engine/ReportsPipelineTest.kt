package ru.hse.logs.engine

import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import ru.hse.logs.dsl.PipelineConfig
import ru.hse.logs.dsl.analyzers
import ru.hse.logs.dsl.reports
import ru.hse.logs.dsl.sources
import ru.hse.logs.model.RecordParser
import ru.hse.logs.source.LogSource
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class ReportsPipelineTest {

    private class SyncMemorySink(private val delayMillis: Long = 0L) : OutputSink {
        private val lock = ReentrantLock()
        private val collected = mutableListOf<String>()
        private val blocks = mutableListOf<List<String>>()

        override fun writeLines(lines: List<String>) {
            if (delayMillis > 0L) Thread.sleep(delayMillis)
            lock.withLock {
                collected += lines
                blocks += lines.toList()
            }
        }

        fun lines(): List<String> = lock.withLock { collected.toList() }
        fun blocks(): List<List<String>> = lock.withLock { blocks.toList() }
    }

    @Test
    fun `afterEach triggers at exact N, 2N, 3N boundaries even when rules do not match`() = runBlocking {
        val file = Files.createTempFile("after-each-", ".ndjson")
        try {
            Files.writeString(
                file,
                """
                {"hit":false}
                {"hit":true}
                {"hit":false}
                {"hit":false}
                {"hit":true}
                """.trimIndent() + "\n",
            )

            val cfg = PipelineConfig(
                sources = sources { file("app") { path = file.toString() } },
                analyzers = analyzers {
                    analyzer("hits") {
                        val count = variable("count", 0L)
                        on("only-true") { R.boolean("hit") } action {
                            count.value += 1
                            countBy("kind", "yes")
                        }
                    }
                },
                reports = reports {
                    report("every2") {
                        analyzers("hits")
                        variables("count")
                        counters("kind", "unused")
                        afterEach(2)
                        stderr()
                    }
                },
            )

            val stderrSink = SyncMemorySink()
            LogPipeline(cfg, stdout = SyncMemorySink(), stderr = stderrSink).run()

            val lines = stderrSink.lines()
            assertContains(lines, "every2\thits\trecords\t2")
            assertContains(lines, "every2\thits\tvar\tcount\t1")
            assertContains(lines, "every2\thits\tcounter\tkind\tyes\t1")
            assertContains(lines, "every2\thits\tcounter\tunused\t(empty)")

            assertContains(lines, "every2\thits\trecords\t4")
            assertFalse(lines.any { it.startsWith("every2\thits\trecords\t5") })
        } finally {
            Files.deleteIfExists(file)
        }
    }

    @Test
    fun `every report runs while input is idle and stops requesting after input finishes`() = runBlocking {
        val cfg = PipelineConfig(
            sources = sources { file("idle") { path = "unused" } },
            analyzers = analyzers {
                analyzer("a") {
                    val total = variable("total", 0L)
                    on("all") action { total.value += 1 }
                }
            },
            reports = reports {
                report("periodic") {
                    analyzers(ALL)
                    variables(ALL)
                    every(30.milliseconds)
                    stdout()
                }
            },
        )

        val slowSource = object : LogSource {
            override val name: String = "idle"
            override suspend fun read(emit: suspend (ru.hse.logs.model.LogRecord) -> Unit) {
                emit(RecordParser.parseLine("{}", "idle", 1, 1))
                delay(140.milliseconds)
            }
        }

        val stdoutSink = SyncMemorySink()
        LogPipeline(cfg, stdout = stdoutSink, sourceFactory = { slowSource }).run()

        val reportHeaders = stdoutSink.lines().filter { it.startsWith("periodic\ta\trecords\t") }
        assertTrue(reportHeaders.size >= 2, "Expected at least 2 periodic reports, got $reportHeaders")
    }

    @Test
    fun `truncates report files once at start and allows multiple reports to share one file`() = runBlocking {
        val inputFile = Files.createTempFile("rep-in-", ".ndjson")
        val reportFile = Files.createTempFile("rep-out-", ".txt")
        try {
            Files.writeString(inputFile, "{}\n{}\n")
            Files.writeString(reportFile, "OLD STALE DATA THAT MUST BE TRUNCATED\n")

            val cfg = PipelineConfig(
                sources = sources { file("src") { path = inputFile.toString() } },
                analyzers = analyzers {
                    analyzer("a") {
                        val v = variable("v", 0L)
                        on("all") action { v.value += 1 }
                    }
                },
                reports = reports {
                    report("r1") {
                        analyzers("a")
                        afterEach(1)
                        file(reportFile.toString())
                    }
                    report("r2") {
                        analyzers("a")
                        variables("v")
                        afterEach(2)
                        file(reportFile.toString())
                    }
                },
            )

            LogPipeline(cfg, stdout = SyncMemorySink()).run()

            val content = Files.readString(reportFile)
            assertFalse(content.contains("OLD STALE DATA"))
            assertContains(content, "r1\ta\trecords\t1")
            assertContains(content, "r1\ta\trecords\t2")
            assertContains(content, "r2\ta\trecords\t2")
            assertContains(content, "r2\ta\tvar\tv\t2")
        } finally {
            Files.deleteIfExists(inputFile)
            Files.deleteIfExists(reportFile)
        }
    }

    @Test
    fun `slow report destination throttles record processing and delivers all afterEach snapshots`() = runBlocking {
        val processedCount = AtomicInteger()

        val cfg = PipelineConfig(
            sources = sources { file("fast") { path = "unused" } },
            analyzers = analyzers {
                analyzer("a") {
                    on("all") action { processedCount.incrementAndGet() }
                }
            },
            reports = reports {
                report("slow_rep") {
                    analyzers("a")
                    afterEach(1)
                    stderr()
                }
            },
        )

        val fastSource = object : LogSource {
            override val name: String = "fast"
            override suspend fun read(emit: suspend (ru.hse.logs.model.LogRecord) -> Unit) {
                for (i in 1..6) {
                    emit(RecordParser.parseLine("{}", "fast", i.toLong(), i.toLong()))
                }
            }
        }

        val slowStderr = SyncMemorySink(delayMillis = 40)
        val job = launch {
            LogPipeline(
                config = cfg,
                stdout = SyncMemorySink(),
                stderr = slowStderr,
                reportQueueCapacity = 1,
                sourceFactory = { fastSource },
            ).run()
        }

        withTimeout(3.seconds) {
            delay(50.milliseconds)
            assertTrue(processedCount.get() < 6, "Expected throttled processing, got ${processedCount.get()}")
        }
        job.join()

        assertEquals(6, processedCount.get())
        assertEquals(6, slowStderr.lines().size)
    }

    @Test
    fun `writes single analyzer snapshot contiguously to shared stdout without interleaving print lines`() = runBlocking {
        val cfg = PipelineConfig(
            sources = sources { file("s") { path = "unused" } },
            analyzers = analyzers {
                analyzer("a") {
                    val v1 = variable("v1", 1L)
                    val v2 = variable("v2", 2L)
                    on("all") action {
                        v1.value += 1
                        v2.value += 1
                        print("line1", v1.value)
                    }
                }
            },
            reports = reports {
                report("rep") {
                    analyzers("a")
                    variables(ALL)
                    afterEach(1)
                    stdout()
                }
            },
        )

        val source = object : LogSource {
            override val name: String = "s"
            override suspend fun read(emit: suspend (ru.hse.logs.model.LogRecord) -> Unit) {
                repeat(10) { idx ->
                    emit(RecordParser.parseLine("{}", "s", idx + 1L, idx + 1L))
                }
            }
        }

        val sharedStdout = SyncMemorySink()
        LogPipeline(cfg, stdout = sharedStdout, sourceFactory = { source }).run()

        val snapshotBlocks = sharedStdout.blocks().filter { it.first().startsWith("rep\t") }
        assertEquals(10, snapshotBlocks.size)
        for (block in snapshotBlocks) {
            assertEquals(3, block.size)
            assertTrue(block[0].startsWith("rep\ta\trecords\t"))
            assertTrue(block[1].startsWith("rep\ta\tvar\tv1\t"))
            assertTrue(block[2].startsWith("rep\ta\tvar\tv2\t"))
        }
    }

    @Test
    fun `report write error stops whole pipeline without executing END`() = runBlocking {
        val endExecuted = AtomicBoolean(false)
        val cfg = PipelineConfig(
            sources = sources { file("s") { path = "unused" } },
            analyzers = analyzers {
                analyzer("a") {
                    END { endExecuted.set(true) }
                }
            },
            reports = reports {
                report("broken_out") {
                    analyzers("a")
                    every(10.milliseconds)
                    stderr()
                }
            },
        )

        val slowSource = object : LogSource {
            override val name: String = "s"
            override suspend fun read(emit: suspend (ru.hse.logs.model.LogRecord) -> Unit) {
                delay(5.seconds)
            }
        }

        val failingStderr = object : OutputSink {
            override fun writeLines(lines: List<String>) {
                throw OutputException("disk full")
            }
        }

        assertFailsWith<OutputException> {
            LogPipeline(cfg, stdout = SyncMemorySink(), stderr = failingStderr, sourceFactory = { slowSource }).run()
        }
        assertFalse(endExecuted.get())
    }
}