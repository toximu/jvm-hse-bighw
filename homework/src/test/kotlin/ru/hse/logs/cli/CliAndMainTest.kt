package ru.hse.logs.cli

import com.sun.net.httpserver.HttpServer
import ru.hse.logs.dsl.InvalidPolicy
import ru.hse.logs.engine.OutputSink
import ru.hse.logs.runCli
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class CliAndMainTest {

    private class MemorySink : OutputSink {
        private val lock = ReentrantLock()
        private val lines = mutableListOf<String>()

        override fun writeLines(lines: List<String>) {
            lock.withLock { this.lines += lines }
        }

        fun all(): List<String> = lock.withLock { lines.toList() }
    }

    @Test
    fun `parses CLI flags and falls back to environment variables`() {
        val env = mapOf(
            "LOGS_DEMO" to "http",
            "LOGS_FILE" to "env.ndjson",
            "LOGS_URL" to "http://127.0.0.1:9090/logs",
            "LOGS_INVALID" to "skip",
            "LOGS_POLL_MS" to "250",
            "LOGS_RETRY_ATTEMPTS" to "5",
        )
        val fromEnv = parseCliOptions(emptyArray(), env)
        assertEquals(DemoKind.HTTP, fromEnv.demo)
        assertEquals("env.ndjson", fromEnv.filePath)
        assertEquals("http://127.0.0.1:9090/logs", fromEnv.url)
        assertEquals(InvalidPolicy.SKIP, fromEnv.invalidPolicy)
        assertEquals(250L, fromEnv.pollMs)
        assertEquals(5, fromEnv.retryAttempts)

        val overridden = parseCliOptions(
            arrayOf("--demo", "combined", "--retry-attempts", "1"),
            env,
        )
        assertEquals(DemoKind.COMBINED, overridden.demo)
        assertEquals(1, overridden.retryAttempts)
    }

    @Test
    fun `rejects invalid CLI options`() {
        assertFailsWith<IllegalArgumentException> { parseCliOptions(arrayOf("--unknown", "x")) }
        assertFailsWith<IllegalArgumentException> { parseCliOptions(arrayOf("--file")) }
        assertFailsWith<IllegalArgumentException> { parseCliOptions(arrayOf("--demo", "weird")) }
        assertFailsWith<IllegalArgumentException> { parseCliOptions(arrayOf("--poll-ms", "0")) }
        assertFailsWith<IllegalArgumentException> { parseCliOptions(arrayOf("--file", "a", "--file", "b")) }
    }

    @Test
    fun `help flag prints usage and exits with 0`() {
        val out = mutableListOf<String>()
        val code = runCli(
            args = arrayOf("--help"),
            printlnOut = { out += it },
        )
        assertEquals(0, code)
        assertContains(out.single(), "--demo")
    }

    @Test
    fun `runs file demo end to end and handles failures with non-zero exit code`() {
        val inputFile = Files.createTempFile("cli-file-", ".ndjson")
        try {
            Files.writeString(
                inputFile,
                """
                {"timestamp":"2026-11-06T12:00:00Z","level":"INFO","service":"auth","message":"ok","duration":10}
                {"timestamp":"2026-11-06T12:00:01Z","level":"ERROR","service":"billing","message":"timeout","duration":1500}
                """.trimIndent() + "\n",
            )

            val stdout = MemorySink()
            val stderr = MemorySink()
            val errors = mutableListOf<String>()

            val code = runCli(
                args = arrayOf("--demo", "file", "--file", inputFile.toString()),
                stdout = stdout,
                stderr = stderr,
                printlnErr = { errors += it },
            )

            assertEquals(0, code)
            assertTrue(errors.isEmpty())
            val outLines = stdout.all()
            assertContains(outLines, "slow_requests\tStarting slow request analysis")
            assertContains(outLines, "slow_requests\t2026-11-06T12:00:01Z\tbilling\ttimeout")
            assertContains(outLines, "slow_requests\tSlow requests:\t1")
            assertContains(outLines, "errors\tErrors:\t1")
            assertContains(outLines, "errors\tservices\tbilling\t1")
        } finally {
            Files.deleteIfExists(inputFile)
        }

        val errMsgs = mutableListOf<String>()
        val failCode = runCli(
            args = arrayOf("--demo", "file", "--file", "/no/such/file.ndjson"),
            stdout = MemorySink(),
            stderr = MemorySink(),
            printlnErr = { errMsgs += it },
        )
        assertEquals(1, failCode)
        assertTrue(errMsgs.isNotEmpty())
    }

    @Test
    fun `runs combined demo against file and mock HTTP server producing report file`() {
        val inputFile = Files.createTempFile("cli-comb-", ".ndjson")
        val reportFile = Files.createTempFile("cli-rep-", ".txt")
        val executor = Executors.newFixedThreadPool(2)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = executor
        server.createContext("/logs") { ex ->
            ex.use {
                val body = """{"records":[{"timestamp":"t2","level":"ERROR","service":"pay","message":"fail","duration":2000}],"nextCursor":null,"done":true}"""
                    .toByteArray(Charsets.UTF_8)
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.write(body)
            }
        }
        server.start()

        try {
            Files.writeString(
                inputFile,
                """{"timestamp":"t1","level":"ERROR","service":"auth","message":"bad","duration":50}""" + "\n",
            )

            val stdout = MemorySink()
            val stderr = MemorySink()
            val code = runCli(
                args = arrayOf(
                    "--demo", "combined",
                    "--file", inputFile.toString(),
                    "--url", "http://127.0.0.1:${server.address.port}/logs",
                    "--report-file", reportFile.toString(),
                    "--report-after", "2",
                    "--report-every-ms", "50",
                ),
                stdout = stdout,
                stderr = stderr,
            )

            assertEquals(0, code)
            assertContains(stdout.all(), "errors\tErrors:\t2")
            val reportText = Files.readString(reportFile)
            assertContains(reportText, "errors_by_service\terrors\trecords\t2")
            assertContains(reportText, "errors_by_service\terrors\tvar\terror_total\t2")
        } finally {
            server.stop(0)
            executor.shutdownNow()
            Files.deleteIfExists(inputFile)
            Files.deleteIfExists(reportFile)
        }
    }
}