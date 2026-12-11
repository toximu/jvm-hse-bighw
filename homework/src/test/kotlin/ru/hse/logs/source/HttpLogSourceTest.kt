package ru.hse.logs.source

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import ru.hse.logs.dsl.HttpSourceConfig
import ru.hse.logs.dsl.InvalidPolicy
import ru.hse.logs.dsl.RetryConfig
import ru.hse.logs.model.LogRecord
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import java.util.concurrent.Executors

class HttpLogSourceTest {

    private fun withMockServer(
        handler: (HttpExchange) -> Unit,
        block: suspend CoroutineScope.(baseUrl: String) -> Unit,
    ) = runBlocking {
        val executor = Executors.newFixedThreadPool(4)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = executor
        server.createContext("/logs") { exchange ->
            exchange.use {
                runCatching { handler(exchange) }
            }
        }
        server.start()
        try {
            block("http://127.0.0.1:${server.address.port}/logs")
        } finally {
            server.stop(0)
            executor.shutdownNow()
        }
    }

    private fun respondJson(exchange: HttpExchange, status: Int, json: String) {
        val bytes = json.toByteArray(Charsets.UTF_8)
        exchange.responseHeaders.set("Content-Type", "application/json; charset=utf-8")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.write(bytes)
    }

    private fun parseCursor(rawQuery: String?): String? {
        if (rawQuery == null) return null
        val pair = rawQuery.split('=', limit = 2)
        return if (pair.size == 2 && pair[0] == "cursor") URLDecoder.decode(pair[1], Charsets.UTF_8) else null
    }

    @Test
    fun `paginates with opaque special-char cursors and handles empty nonterminal pages`() = withMockServer({ ex ->
        when (parseCursor(ex.requestURI.rawQuery)) {
            null -> respondJson(
                ex, 200,
                """{"records":[{"id":1}],"nextCursor":"страница 1 /+?=&","done":false}""",
            )
            "страница 1 /+?=&" -> respondJson(
                ex, 200,
                """{"records":[],"nextCursor":"page-2","done":false}""",
            )
            "page-2" -> respondJson(
                ex, 200,
                """{"records":[{"id":2},{"id":3}],"nextCursor":null,"done":true}""",
            )
            else -> respondJson(ex, 400, """{"error":"bad cursor"}""")
        }
    }) { url ->
        val source = HttpLogSource(
            HttpSourceConfig(
                name = "api",
                url = url,
                poll = 10.milliseconds,
                timeout = 2.seconds,
                retry = RetryConfig(0, 10.milliseconds),
                maxResponseBytes = 65_536,
                invalid = InvalidPolicy.FAIL,
            )
        )
        val records = mutableListOf<LogRecord>()
        source.read { records += it }

        assertEquals(listOf(1.0, 2.0, 3.0), records.map { it.number("id") })
        assertEquals(listOf(1L, 2L, 3L), records.map { it.metadata.recordNumber })
    }

    @Test
    fun `retries on 429 and 503 resetting counter per page and fails when attempts exhausted`() {
        val page0Calls = AtomicInteger()
        val page1Calls = AtomicInteger()

        withMockServer({ ex ->
            when (parseCursor(ex.requestURI.rawQuery)) {
                null -> {
                    if (page0Calls.incrementAndGet() <= 2) {
                        respondJson(ex, 429, """{"error":"rate limit"}""")
                    } else {
                        respondJson(ex, 200, """{"records":[{"id":1}],"nextCursor":"p1","done":false}""")
                    }
                }
                "p1" -> {
                    if (page1Calls.incrementAndGet() <= 2) {
                        respondJson(ex, 503, """{"error":"unavailable"}""")
                    } else {
                        respondJson(ex, 200, """{"records":[{"id":2}],"nextCursor":null,"done":true}""")
                    }
                }
                else -> respondJson(ex, 400, """{}""")
            }
        }) { url ->
            val okSource = HttpLogSource(
                HttpSourceConfig(
                    name = "retry-ok",
                    url = url,
                    poll = 5.milliseconds,
                    timeout = 2.seconds,
                    retry = RetryConfig(attempts = 2, delay = 10.milliseconds),
                    maxResponseBytes = 65_536,
                    invalid = InvalidPolicy.FAIL,
                )
            )
            val records = mutableListOf<LogRecord>()
            okSource.read { records += it }
            assertEquals(listOf(1.0, 2.0), records.map { it.number("id") })
            assertEquals(3, page0Calls.get())
            assertEquals(3, page1Calls.get())
        }

        val always503Calls = AtomicInteger()
        withMockServer({ ex ->
            always503Calls.incrementAndGet()
            respondJson(ex, 503, """{"error":"down"}""")
        }) { url ->
            val failSource = HttpLogSource(
                HttpSourceConfig(
                    name = "retry-fail",
                    url = url,
                    poll = 5.milliseconds,
                    timeout = 2.seconds,
                    retry = RetryConfig(attempts = 2, delay = 10.milliseconds),
                    maxResponseBytes = 65_536,
                    invalid = InvalidPolicy.FAIL,
                )
            )
            assertFailsWith<SourceException> { failSource.read {} }
            assertEquals(3, always503Calls.get())
        }
    }

    @Test
    fun `does not retry on 404 or invalid envelope even with SKIP policy`() {
        val notFoundCalls = AtomicInteger()
        withMockServer({ ex ->
            notFoundCalls.incrementAndGet()
            respondJson(ex, 404, """{"error":"not found"}""")
        }) { url ->
            val src = HttpLogSource(
                HttpSourceConfig(
                    name = "not-found",
                    url = url,
                    poll = 5.milliseconds,
                    timeout = 2.seconds,
                    retry = RetryConfig(attempts = 3, delay = 10.milliseconds),
                    maxResponseBytes = 65_536,
                    invalid = InvalidPolicy.SKIP,
                )
            )
            assertFailsWith<SourceException> { src.read {} }
            assertEquals(1, notFoundCalls.get())
        }

        val badEnvelopeCalls = AtomicInteger()
        withMockServer({ ex ->
            badEnvelopeCalls.incrementAndGet()
            respondJson(ex, 200, """{"records":[],"nextCursor":null,"done":"not-a-boolean"}""")
        }) { url ->
            val src = HttpLogSource(
                HttpSourceConfig(
                    name = "bad-env",
                    url = url,
                    poll = 5.milliseconds,
                    timeout = 2.seconds,
                    retry = RetryConfig(attempts = 3, delay = 10.milliseconds),
                    maxResponseBytes = 65_536,
                    invalid = InvalidPolicy.SKIP,
                )
            )
            assertFailsWith<SourceException> { src.read {} }
            assertEquals(1, badEnvelopeCalls.get())
        }
    }

    @Test
    fun `retries on timeout and fails if server stays slow`() {
        val calls = AtomicInteger()
        withMockServer({ ex ->
            calls.incrementAndGet()
            Thread.sleep(400)
            respondJson(ex, 200, """{"records":[],"nextCursor":null,"done":true}""")
        }) { url ->
            val src = HttpLogSource(
                HttpSourceConfig(
                    name = "slow",
                    url = url,
                    poll = 5.milliseconds,
                    timeout = 80.milliseconds,
                    retry = RetryConfig(attempts = 1, delay = 10.milliseconds),
                    maxResponseBytes = 65_536,
                    invalid = InvalidPolicy.FAIL,
                )
            )
            assertFailsWith<SourceException> { src.read {} }
            assertEquals(2, calls.get())
        }
    }

    @Test
    fun `retries when response body stalls after headers arrive`() {
        val calls = AtomicInteger()
        withMockServer({ exchange ->
            if (calls.incrementAndGet() == 1) {
                exchange.sendResponseHeaders(200, 100)
                exchange.responseBody.write('{'.code)
                exchange.responseBody.flush()
                Thread.sleep(5_000)
            } else {
                respondJson(exchange, 200, """{"records":[{"level":"INFO"}],"nextCursor":null,"done":true}""")
            }
        }) { url ->
            val source = HttpLogSource(
                HttpSourceConfig(
                    name = "stalled",
                    url = url,
                    poll = 5.milliseconds,
                    timeout = 500.milliseconds,
                    retry = RetryConfig(attempts = 1, delay = 10.milliseconds),
                    maxResponseBytes = 65_536,
                    invalid = InvalidPolicy.FAIL,
                )
            )
            val records = mutableListOf<LogRecord>()
            withTimeout(3.seconds) { source.read { records += it } }
            assertEquals(2, calls.get())
            assertEquals(1, records.size)
        }
    }

    @Test
    fun `aborts oversized response without retrying`() {
        val calls = AtomicInteger()
        val largeMessage = "x".repeat(50_000)
        withMockServer({ ex ->
            calls.incrementAndGet()
            respondJson(
                ex, 200,
                """{"records":[{"message":"$largeMessage"}],"nextCursor":null,"done":true}""",
            )
        }) { url ->
            val src = HttpLogSource(
                HttpSourceConfig(
                    name = "huge",
                    url = url,
                    poll = 5.milliseconds,
                    timeout = 2.seconds,
                    retry = RetryConfig(attempts = 3, delay = 10.milliseconds),
                    maxResponseBytes = 1024,
                    invalid = InvalidPolicy.SKIP,
                )
            )
            val ex = assertFailsWith<SourceException> { src.read {} }
            assertContains(ex.message!!, "maxResponseBytes")
            assertEquals(1, calls.get())
        }
    }

    @Test
    fun `handles invalid records in page according to FAIL and SKIP policies`() = withMockServer({ ex ->
        respondJson(
            ex, 200,
            """{"records":[{"id":1},"bad-record",{"id":2}],"nextCursor":null,"done":true}""",
        )
    }) { url ->
        val failSource = HttpLogSource(
            HttpSourceConfig(
                name = "fail-rec",
                url = url,
                poll = 5.milliseconds,
                timeout = 2.seconds,
                retry = RetryConfig(0, 10.milliseconds),
                maxResponseBytes = 65_536,
                invalid = InvalidPolicy.FAIL,
            )
        )
        assertFailsWith<SourceException> { failSource.read {} }

        val warnings = mutableListOf<String>()
        val skipSource = HttpLogSource(
            HttpSourceConfig(
                name = "skip-rec",
                url = url,
                poll = 5.milliseconds,
                timeout = 2.seconds,
                retry = RetryConfig(0, 10.milliseconds),
                maxResponseBytes = 65_536,
                invalid = InvalidPolicy.SKIP,
            ),
            warnings = WarningReporter { warnings += it },
        )
        val records = mutableListOf<LogRecord>()
        skipSource.read { records += it }

        assertEquals(listOf(1.0, 2.0), records.map { it.number("id") })
        assertEquals(1, warnings.size)
        assertContains(warnings.single(), "skip-rec")
    }

    @Test
    fun `cancels cleanly during endless polling`() = withMockServer({ ex ->
        when (parseCursor(ex.requestURI.rawQuery)) {
            null -> respondJson(ex, 200, """{"records":[{"id":1}],"nextCursor":"tail","done":false}""")
            else -> respondJson(ex, 200, """{"records":[],"nextCursor":"tail","done":false}""")
        }
    }) { url ->
        val src = HttpLogSource(
            HttpSourceConfig(
                name = "endless",
                url = url,
                poll = 20.milliseconds,
                timeout = 2.seconds,
                retry = RetryConfig(0, 10.milliseconds),
                maxResponseBytes = 65_536,
                invalid = InvalidPolicy.FAIL,
            )
        )
        val records = mutableListOf<LogRecord>()
        val job = launch { src.read { records += it } }

        withTimeout(2.seconds) {
            while (records.isEmpty()) delay(10.milliseconds)
        }
        assertTrue(records.size == 1)
        job.cancelAndJoin()
    }
}