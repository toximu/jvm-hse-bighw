package ru.hse.logs.engine

import ru.hse.logs.dsl.ItemSelection
import ru.hse.logs.dsl.analyzers
import ru.hse.logs.model.FieldAccessException
import ru.hse.logs.model.RecordParser
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class AnalyzerRunnerTest {

    private class MemoryOutputSink : OutputSink {
        val lines = mutableListOf<String>()

        override fun writeLines(lines: List<String>) {
            this.lines += lines
        }
    }

    @Test
    fun `executes errors_by_service with sorted counter report and tab separation`() {
        val cfg = analyzers {
            analyzer("errors_by_service") {
                on("count-errors") { R.stringOrNull("level") == "ERROR" } action {
                    countBy("services", R.string("service"))
                }
                END {
                    print("Errors:", 3L)
                    report("services")
                }
            }
        }.analyzers.single()

        val sink = MemoryOutputSink()
        val runner = AnalyzerRunner(cfg, sink)
        runner.runBegin()

        val inputs = listOf(
            """{"level":"INFO","service":"auth"}""",
            """{"level":"ERROR","service":"orders"}""",
            """{"level":"ERROR","service":"billing"}""",
            """{"level":"ERROR","service":"billing"}""",
        )
        inputs.forEachIndexed { idx, line ->
            runner.processRecord(RecordParser.parseLine(line, "app", idx + 1L, idx + 1L))
        }
        runner.runEnd()

        assertEquals(4L, runner.processedRecords)
        assertEquals(
            listOf(
                "errors_by_service\tErrors:\t3",
                "errors_by_service\tservices\tbilling\t2",
                "errors_by_service\tservices\torders\t1",
            ),
            sink.lines,
        )
    }

    @Test
    fun `executes multiple BEGIN and END blocks in order even on empty input`() {
        val cfg = analyzers {
            analyzer("lifecycle") {
                val total = variable("total", 0L)

                BEGIN {
                    total.value = 10L
                    print("Starting")
                }
                BEGIN {
                    print("Initial total:", total.value)
                }

                on("all") action {
                    total.value += 1
                }

                END {
                    print("Final total:", total.value)
                }
                END {
                    print("Finished")
                }
            }
        }.analyzers.single()

        val emptySink = MemoryOutputSink()
        val emptyRunner = AnalyzerRunner(cfg, emptySink)
        emptyRunner.runBegin()
        emptyRunner.runEnd()

        assertEquals(0L, emptyRunner.processedRecords)
        assertEquals(
            listOf(
                "lifecycle\tStarting",
                "lifecycle\tInitial total:\t10",
                "lifecycle\tFinal total:\t10",
                "lifecycle\tFinished",
            ),
            emptySink.lines,
        )

        val twoSink = MemoryOutputSink()
        val twoRunner = AnalyzerRunner(cfg, twoSink)
        twoRunner.runBegin()
        twoRunner.processRecord(RecordParser.parseLine("{}", "src", 1, 1))
        twoRunner.processRecord(RecordParser.parseLine("{}", "src", 2, 2))
        twoRunner.runEnd()

        assertEquals(2L, twoRunner.processedRecords)
        assertEquals(
            listOf(
                "lifecycle\tStarting",
                "lifecycle\tInitial total:\t10",
                "lifecycle\tFinal total:\t12",
                "lifecycle\tFinished",
            ),
            twoSink.lines,
        )
    }

    @Test
    fun `formats FieldValue and FieldValue Null cleanly in print`() {
        val cfg = analyzers {
            analyzer("slow_requests") {
                on("slow") { (R.numberOrNull("duration") ?: 0.0) >= 1000.0 } action {
                    print(R["timestamp"], R["service"], R["message"], R["missing"])
                }
            }
        }.analyzers.single()

        val sink = MemoryOutputSink()
        val runner = AnalyzerRunner(cfg, sink)
        runner.processRecord(
            RecordParser.parseLine(
                """{"timestamp":"2026-11-06T12:00:00Z","service":"billing","duration":1500,"message":null}""",
                "app", 1, 1,
            )
        )

        assertEquals(
            listOf("slow_requests\t2026-11-06T12:00:00Z\tbilling\tnull\tnull"),
            sink.lines,
        )
    }

    @Test
    fun `executes all matching rules sequentially and exposes state updates to subsequent rules`() {
        val cfg = analyzers {
            analyzer("chain") {
                val hits = variable("hits", 0L)
                on("first") { R.boolean("flag") } action {
                    hits.value += 1
                    print("first", hits.value)
                }
                on("second") { hits.value == 1L } action {
                    hits.value += 10
                    print("second", hits.value)
                }
            }
        }.analyzers.single()

        val sink = MemoryOutputSink()
        val runner = AnalyzerRunner(cfg, sink)
        runner.processRecord(RecordParser.parseLine("""{"flag":true}""", "src", 1, 1))

        assertEquals(listOf("chain\tfirst\t1", "chain\tsecond\t11"), sink.lines)
    }

    @Test
    fun `empty counter produces no lines and counters have separate namespace from variables`() {
        val cfg = analyzers {
            analyzer("ns") {
                val x = variable("x", 10L)
                on("all") action { countBy("x", "k") }
                END {
                    print("var", x.value)
                    report("x")
                    report("unused")
                }
            }
        }.analyzers.single()

        val sink = MemoryOutputSink()
        val runner = AnalyzerRunner(cfg, sink)
        runner.processRecord(RecordParser.parseLine("{}", "s", 1, 1))
        runner.runEnd()

        assertEquals(listOf("ns\tvar\t10", "ns\tx\tk\t1"), sink.lines)
    }

    @Test
    fun `wraps errors in BEGIN, END, condition, and action with full diagnostic context`() {
        val badConditionCfg = analyzers {
            analyzer("a1") {
                on("cond-err") { R.number("service") > 0 } action {}
            }
        }.analyzers.single()

        val runner1 = AnalyzerRunner(badConditionCfg, MemoryOutputSink())
        val ex1 = assertFailsWith<AnalyzerExecutionException> {
            runner1.processRecord(RecordParser.parseLine("""{"service":"billing"}""", "app", 3, 7))
        }
        assertEquals("a1", ex1.analyzerName)
        assertContains(ex1.stage, "cond-err")
        assertContains(ex1.message!!, "app")
        assertContains(ex1.message!!, "3")
        assertContains(ex1.message!!, "7")
        assertIs<FieldAccessException>(ex1.cause)
        assertEquals(0L, runner1.processedRecords)

        val badActionCfg = analyzers {
            analyzer("a2") {
                on("act-err") action { R.string("missing") }
            }
        }.analyzers.single()

        val runner2 = AnalyzerRunner(badActionCfg, MemoryOutputSink())
        val ex2 = assertFailsWith<AnalyzerExecutionException> {
            runner2.processRecord(RecordParser.parseElement(
                kotlinx.serialization.json.buildJsonObject {},
                sourceName = "http-src",
                recordNumber = 9,
            ))
        }
        assertEquals("a2", ex2.analyzerName)
        assertContains(ex2.stage, "act-err")
        assertContains(ex2.message!!, "http-src")
        assertContains(ex2.message!!, "9")
        assertIs<FieldAccessException>(ex2.cause)

        val badLifecycleCfg = analyzers {
            analyzer("a3") {
                BEGIN { error("boom in begin") }
                END { error("boom in end") }
            }
        }.analyzers.single()

        val runner3 = AnalyzerRunner(badLifecycleCfg, MemoryOutputSink())
        val exBegin = assertFailsWith<AnalyzerExecutionException> { runner3.runBegin() }
        assertContains(exBegin.stage, "BEGIN")
        assertIs<IllegalStateException>(exBegin.cause)

        val exEnd = assertFailsWith<AnalyzerExecutionException> { runner3.runEnd() }
        assertContains(exEnd.stage, "END")
        assertIs<IllegalStateException>(exEnd.cause)
    }

    @Test
    fun `snapshot is immutable and reflects exact boundary between records`() {
        val cfg = analyzers {
            analyzer("snap") {
                val count = variable("count", 0L)
                on("all") action {
                    count.value += 1
                    countBy("items", R.string("item"))
                }
            }
        }.analyzers.single()

        val runner = AnalyzerRunner(cfg, MemoryOutputSink())
        runner.processRecord(RecordParser.parseLine("""{"item":"a"}""", "s", 1, 1))

        val snapshot = runner.takeSnapshot(
            variableSelection = ItemSelection.All,
            counterSelection = ItemSelection.Names(listOf("items", "emptyCounter")),
        )

        runner.processRecord(RecordParser.parseLine("""{"item":"a"}""", "s", 2, 2))

        assertEquals("snap", snapshot.analyzerName)
        assertEquals(1L, snapshot.processedRecords)
        assertEquals(mapOf<String, Any>("count" to 1L), snapshot.variables)
        assertEquals(
            mapOf(
                "items" to mapOf("a" to 1L),
                "emptyCounter" to emptyMap(),
            ),
            snapshot.counters,
        )
    }
}