package ru.hse.logs.source

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import ru.hse.logs.dsl.FileMode
import ru.hse.logs.dsl.FileSourceConfig
import ru.hse.logs.dsl.InvalidPolicy
import ru.hse.logs.model.LogRecord
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class FileLogSourceTest {

    @Test
    fun `once mode reads all records including last line without trailing newline`() = runBlocking {
        val file = Files.createTempFile("once-", ".ndjson")
        try {
            Files.writeString(
                file,
                """{"id":1,"msg":"first"}""" + "\n" + """{"id":2,"msg":"last"}""",
            )
            val source = FileLogSource(
                FileSourceConfig("app", file.toString(), FileMode.ONCE, InvalidPolicy.FAIL)
            )
            val records = mutableListOf<LogRecord>()
            source.read { records += it }

            assertEquals(listOf(1.0, 2.0), records.map { it.number("id") })
            assertEquals(listOf(1L, 2L), records.map { it.metadata.recordNumber })
            assertEquals(listOf(1L, 2L), records.map { it.metadata.lineNumber })
        } finally {
            Files.deleteIfExists(file)
        }
    }

    @Test
    fun `once mode completes with zero records on empty file`() = runBlocking {
        val file = Files.createTempFile("empty-", ".ndjson")
        try {
            val source = FileLogSource(
                FileSourceConfig("empty", file.toString(), FileMode.ONCE, InvalidPolicy.FAIL)
            )
            val records = mutableListOf<LogRecord>()
            source.read { records += it }
            assertEquals(0, records.size)
        } finally {
            Files.deleteIfExists(file)
        }
    }

    @Test
    fun `invalid policy FAIL stops and SKIP emits warning and preserves line numbers`() = runBlocking {
        val file = Files.createTempFile("invalid-", ".ndjson")
        try {
            Files.writeString(
                file,
                """
                {"id":1}

                not json
                {"id":2}
                """.trimIndent() + "\n",
            )

            val failSource = FileLogSource(
                FileSourceConfig("fail-src", file.toString(), FileMode.ONCE, InvalidPolicy.FAIL)
            )
            val failEx = assertFailsWith<SourceException> {
                failSource.read {}
            }
            assertEquals("fail-src", failEx.sourceName)
            assertContains(failEx.message!!, "line 2")

            val warnings = mutableListOf<String>()
            val skipSource = FileLogSource(
                FileSourceConfig("skip-src", file.toString(), FileMode.ONCE, InvalidPolicy.SKIP),
                warnings = WarningReporter { warnings += it },
            )
            val records = mutableListOf<LogRecord>()
            skipSource.read { records += it }

            assertEquals(listOf(1.0, 2.0), records.map { it.number("id") })
            assertEquals(listOf(1L, 2L), records.map { it.metadata.recordNumber })
            assertEquals(listOf(1L, 4L), records.map { it.metadata.lineNumber })
            assertEquals(2, warnings.size)
            assertContains(warnings[0], "line=2")
            assertContains(warnings[1], "line=3")
        } finally {
            Files.deleteIfExists(file)
        }
    }

    @Test
    fun `missing file throws SourceException`() = runBlocking {
        val source = FileLogSource(
            FileSourceConfig("missing", "/nonexistent/path/to/file.ndjson", FileMode.ONCE, InvalidPolicy.SKIP)
        )
        val ex = assertFailsWith<SourceException> { source.read {} }
        assertEquals("missing", ex.sourceName)
    }

    @Test
    fun `follow mode waits for newline before processing incomplete line and stops on cancellation`() = runBlocking {
        val file = Files.createTempFile("follow-", ".ndjson")
        try {
            Files.writeString(file, """{"id":1}""" + "\n")
            val source = FileLogSource(
                FileSourceConfig("tail", file.toString(), FileMode.FOLLOW, InvalidPolicy.FAIL),
                followPollInterval = 20.milliseconds,
            )

            val records = mutableListOf<LogRecord>()
            val job = launch {
                source.read { records += it }
            }

            withTimeout(3.seconds) {
                while (records.size < 1) delay(10.milliseconds)

                Files.writeString(file, """{"id":2""", StandardOpenOption.APPEND)
                delay(120.milliseconds)
                assertEquals(1, records.size)

                Files.writeString(file, "}\n", StandardOpenOption.APPEND)
                while (records.size < 2) delay(10.milliseconds)
            }

            assertEquals(listOf(1.0, 2.0), records.map { it.number("id") })
            job.cancelAndJoin()
        } finally {
            Files.deleteIfExists(file)
        }
    }
}