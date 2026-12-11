package ru.hse.logs.engine

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.io.TempDir
import ru.hse.logs.dsl.ConfigurationException
import ru.hse.logs.dsl.PipelineConfig
import ru.hse.logs.dsl.analyzers
import ru.hse.logs.dsl.reports
import ru.hse.logs.dsl.sources
import ru.hse.logs.model.RecordParser
import ru.hse.logs.source.LogSource
import ru.hse.logs.source.SourceException
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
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

class LogPipelineTest {

    private class SyncMemorySink : OutputSink {
        private val lock = ReentrantLock()
        private val collected = mutableListOf<String>()

        override fun writeLines(lines: List<String>) {
            lock.withLock {
                collected += lines
            }
        }

        fun snapshot(): List<String> = lock.withLock { collected.toList() }
    }

    @Test
    fun `reads each source once and fans out to multiple concurrent analyzers preserving per-source order`() = runBlocking {
        val file1 = Files.createTempFile("p1-", ".ndjson")
        val file2 = Files.createTempFile("p2-", ".ndjson")
        val httpPageRequests = AtomicInteger()
        val executor = Executors.newFixedThreadPool(2)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = executor
        server.createContext("/logs") { ex ->
            ex.use {
                httpPageRequests.incrementAndGet()
                val body = """{"records":[{"src":"http","seq":1,"level":"ERROR","service":"pay"},{"src":"http","seq":2,"level":"INFO","service":"pay"}],"nextCursor":null,"done":true}"""
                    .toByteArray(Charsets.UTF_8)
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.write(body)
            }
        }
        server.start()

        try {
            Files.writeString(
                file1,
                """
                {"src":"f1","seq":1,"level":"ERROR","service":"auth"}
                {"src":"f1","seq":2,"level":"ERROR","service":"auth"}
                """.trimIndent() + "\n",
            )
            Files.writeString(
                file2,
                """{"src":"f2","seq":1,"level":"INFO","service":"billing"}""" + "\n",
            )

            val cfg = PipelineConfig(
                sources = sources {
                    file("f1") { path = file1.toString(); mode = ONCE }
                    file("f2") { path = file2.toString(); mode = ONCE }
                    http("api") { url = "http://127.0.0.1:${server.address.port}/logs" }
                },
                analyzers = analyzers {
                    analyzer("errors") {
                        on("err") { R.string("level") == "ERROR" } action {
                            countBy("services", R.string("service"))
                        }
                        END { report("services") }
                    }
                    analyzer("order_check") {
                        val lastHttpSeq = variable("lastHttpSeq", 0.0)
                        val lastF1Seq = variable("lastF1Seq", 0.0)

                        on("check") action {
                            val src = R.string("src")
                            val seq = R.number("seq")
                            if (src == "http") {
                                check(seq > lastHttpSeq.value) { "HTTP out of order: $seq" }
                                lastHttpSeq.value = seq
                            } else if (src == "f1") {
                                check(seq > lastF1Seq.value) { "f1 out of order: $seq" }
                                lastF1Seq.value = seq
                            }
                        }
                        END {
                            print("done", lastHttpSeq.value, lastF1Seq.value)
                        }
                    }
                },
            )

            val sink = SyncMemorySink()
            val stats = LogPipeline(cfg, stdout = sink).run()

            assertEquals(1, httpPageRequests.get())
            assertEquals(mapOf("errors" to 5L, "order_check" to 5L), stats)

            val lines = sink.snapshot()
            assertContains(lines, "errors\tservices\tauth\t2")
            assertContains(lines, "errors\tservices\tpay\t1")
            assertContains(lines, "order_check\tdone\t2.0\t2.0")
        } finally {
            server.stop(0)
            executor.shutdownNow()
            Files.deleteIfExists(file1)
            Files.deleteIfExists(file2)
        }
    }

    @Test
    fun `applies backpressure to sources when analyzer is slow`() = runBlocking {
        val emittedCount = AtomicInteger()
        val processedCount = AtomicInteger()

        val cfg = PipelineConfig(
            sources = sources {
                file("synthetic") { path = "unused.ndjson" }
            },
            analyzers = analyzers {
                analyzer("slow") {
                    on("all") action {
                        Thread.sleep(40)
                        processedCount.incrementAndGet()
                    }
                }
            },
        )

        val fakeSource = object : LogSource {
            override val name: String = "synthetic"
            override suspend fun read(emit: suspend (ru.hse.logs.model.LogRecord) -> Unit) {
                for (i in 1..20) {
                    emit(RecordParser.parseLine("""{"i":$i}""", "synthetic", i.toLong(), i.toLong()))
                    emittedCount.incrementAndGet()
                }
            }
        }

        val sink = SyncMemorySink()
        val pipeline = LogPipeline(
            config = cfg,
            stdout = sink,
            channelCapacity = 2,
            sourceFactory = { fakeSource },
        )

        val job = launch { pipeline.run() }
        withTimeout(3.seconds) {
            while (processedCount.get() < 3) delay(10.milliseconds)
            val lead = emittedCount.get() - processedCount.get()
            assertTrue(lead <= 4, "Expected bounded backpressure lead <= 4, got $lead")
        }
        job.join()
        assertEquals(20, emittedCount.get())
        assertEquals(20, processedCount.get())
    }

    @Test
    fun `runs BEGIN and END when sources are empty`() = runBlocking {
        val cfg = PipelineConfig(
            sources = sources {},
            analyzers = analyzers {
                analyzer("a") {
                    BEGIN { print("begin") }
                    END { print("end") }
                }
            },
        )
        val sink = SyncMemorySink()
        val stats = LogPipeline(cfg, stdout = sink).run()

        assertEquals(mapOf("a" to 0L), stats)
        assertEquals(listOf("a\tbegin", "a\tend"), sink.snapshot())
    }

    @Test
    fun `does not run END on rule error and cancels running sources`() = runBlocking {
        val followFile = Files.createTempFile("follow-err-", ".ndjson")
        val endExecuted = AtomicBoolean(false)
        val followCancelled = AtomicBoolean(false)

        try {
            Files.writeString(followFile, """{"bad":"not-a-number"}""" + "\n")

            val cfg = PipelineConfig(
                sources = sources {
                    file("tail") { path = followFile.toString(); mode = FOLLOW }
                },
                analyzers = analyzers {
                    analyzer("failing") {
                        on("fail") action { R.number("bad") }
                        END { endExecuted.set(true) }
                    }
                    analyzer("healthy") {
                        END { endExecuted.set(true) }
                    }
                },
            )

            val wrappedSource = object : LogSource {
                override val name: String = "tail"
                override suspend fun read(emit: suspend (ru.hse.logs.model.LogRecord) -> Unit) {
                    try {
                        emit(RecordParser.parseLine("""{"bad":"not-a-number"}""", "tail", 1, 1))
                        delay(10.seconds)
                    } catch (e: CancellationException) {
                        followCancelled.set(true)
                        throw e
                    }
                }
            }

            assertFailsWith<AnalyzerExecutionException> {
                LogPipeline(cfg, stdout = SyncMemorySink(), sourceFactory = { wrappedSource }).run()
            }
            assertFalse(endExecuted.get(), "END must not run after failure")
            assertTrue(followCancelled.get(), "Running FOLLOW source must be cancelled on failure")
        } finally {
            Files.deleteIfExists(followFile)
        }
    }

    @Test
    fun `checks report file aliases again before opening output`(@TempDir dir: Path) = runBlocking {
        val input = Files.writeString(dir.resolve("input.ndjson"), "{}")
        val output = dir.resolve("report.txt")
        val cfg = PipelineConfig(
            sources = sources { file("app") { path = input.toString() } },
            analyzers = analyzers { analyzer("a") {} },
            reports = reports {
                report("r") {
                    analyzers(ALL)
                    afterEach(1)
                    file(output.toString())
                }
            },
        )

        Files.createSymbolicLink(output, input.fileName)

        assertFailsWith<ConfigurationException> { LogPipeline(cfg).run() }
        assertEquals("{}", Files.readString(input))
    }

    @Test
    fun `does not run END while another analyzer handles the final record`() = runBlocking {
        val endExecuted = AtomicBoolean(false)
        val cfg = PipelineConfig(
            sources = sources { file("input") { path = "unused.ndjson" } },
            analyzers = analyzers {
                analyzer("fast") { END { endExecuted.set(true) } }
                analyzer("slow") {
                    on("last") action {
                        Thread.sleep(300)
                        error("failure on final record")
                    }
                }
            },
        )
        val input = object : LogSource {
            override val name = "input"

            override suspend fun read(emit: suspend (ru.hse.logs.model.LogRecord) -> Unit) {
                emit(RecordParser.parseLine("{}", name, 1, 1))
            }
        }

        assertFailsWith<AnalyzerExecutionException> {
            LogPipeline(cfg, stdout = SyncMemorySink(), sourceFactory = { input }).run()
        }
        assertFalse(endExecuted.get())
    }

    @Test
    fun `does not read sources when BEGIN fails`() = runBlocking {
        val sourceOpened = AtomicBoolean(false)
        val endExecuted = AtomicBoolean(false)

        val cfg = PipelineConfig(
            sources = sources { file("s") { path = "unused" } },
            analyzers = analyzers {
                analyzer("bad_begin") {
                    BEGIN { error("init failed") }
                    END { endExecuted.set(true) }
                }
            },
        )

        val spySource = object : LogSource {
            override val name: String = "s"
            override suspend fun read(emit: suspend (ru.hse.logs.model.LogRecord) -> Unit) {
                sourceOpened.set(true)
            }
        }

        assertFailsWith<AnalyzerExecutionException> {
            LogPipeline(cfg, stdout = SyncMemorySink(), sourceFactory = { spySource }).run()
        }
        assertFalse(sourceOpened.get())
        assertFalse(endExecuted.get())
    }

    @Test
    fun `cancels cleanly on external cancellation without running END`() = runBlocking {
        val endExecuted = AtomicBoolean(false)
        val sourceStarted = AtomicBoolean(false)
        val sourceCancelled = AtomicBoolean(false)

        val cfg = PipelineConfig(
            sources = sources { file("endless") { path = "unused"; mode = FOLLOW } },
            analyzers = analyzers {
                analyzer("a") {
                    END { endExecuted.set(true) }
                }
            },
        )

        val endlessSource = object : LogSource {
            override val name: String = "endless"
            override suspend fun read(emit: suspend (ru.hse.logs.model.LogRecord) -> Unit) {
                sourceStarted.set(true)
                try {
                    delay(30.seconds)
                } catch (e: CancellationException) {
                    sourceCancelled.set(true)
                    throw e
                }
            }
        }

        val job = launch {
            LogPipeline(cfg, stdout = SyncMemorySink(), sourceFactory = { endlessSource }).run()
        }
        withTimeout(2.seconds) {
            while (!sourceStarted.get()) delay(10.milliseconds)
        }
        job.cancelAndJoin()

        assertTrue(sourceCancelled.get())
        assertFalse(endExecuted.get())
    }

    @Test
    fun `stops everything if a source fails`() = runBlocking {
        val endExecuted = AtomicBoolean(false)
        val cfg = PipelineConfig(
            sources = sources { file("broken") { path = "/no/such/file.ndjson" } },
            analyzers = analyzers {
                analyzer("a") {
                    END { endExecuted.set(true) }
                }
            },
        )

        assertFailsWith<SourceException> {
            LogPipeline(cfg, stdout = SyncMemorySink()).run()
        }
        assertFalse(endExecuted.get())
    }
}