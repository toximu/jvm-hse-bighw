package ru.hse.logs.dsl

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class AnalyzersDslTest {

    @Test
    fun `builds specification example analyzers config`() {
        val processing = analyzers {
            analyzer("errors") {
                on("count-errors") { R.stringOrNull("level") == "ERROR" } action {
                    countBy("services", R.string("service"))
                }
                END {
                    report("services")
                }
            }
            analyzer("slow_requests") {
                val total = variable("total", 0L)

                BEGIN {
                    print("Starting slow request analysis")
                }

                on("slow") {
                    (R.numberOrNull("duration") ?: 0.0) >= 1000.0
                } action {
                    total.value += 1
                    print(R["timestamp"], R["service"], R["message"])
                }
                END {
                    print("Slow requests:", total.value)
                }
            }
        }

        assertEquals(2, processing.analyzers.size)

        val errors = processing.analyzers[0]
        assertEquals("errors", errors.name)
        assertEquals(1, errors.rules.size)
        assertNotNull(errors.rules[0].condition)
        assertEquals(1, errors.endBlocks.size)

        val slow = processing.analyzers[1]
        assertEquals("slow_requests", slow.name)
        assertEquals(1, slow.variables.size)
        assertEquals("total", slow.variables[0].name)
        assertEquals(0L, slow.variables[0].initialValue)
        assertEquals(1, slow.beginBlocks.size)
        assertEquals(1, slow.rules.size)
        assertEquals(1, slow.endBlocks.size)
    }

    @Test
    fun `supports unconditional rules and multiple BEGIN END blocks`() {
        val cfg = analyzers {
            analyzer("lifecycle") {
                val total = variable("total", 0L)
                val label = variable("label", "ok")
                val active = variable("active", true)

                BEGIN { total.value = 10L }
                BEGIN { print(total.value, label.value, active.value) }
                on("all") action { total.value += 1 }
                END { print(total.value) }
                END { print("done") }
            }
        }

        val analyzer = cfg.analyzers.single()
        assertEquals(3, analyzer.variables.size)
        assertEquals(2, analyzer.beginBlocks.size)
        assertEquals(2, analyzer.endBlocks.size)
        assertEquals(1, analyzer.rules.size)
        assertNull(analyzer.rules.single().condition)
    }

    @Test
    fun `rejects duplicate analyzer, rule, and variable names`() {
        val dupAnalyzer = assertFailsWith<ConfigurationException> {
            analyzers {
                analyzer("a") {}
                analyzer("a") {}
            }
        }
        assertContains(dupAnalyzer.message!!, "a")

        val dupRule = assertFailsWith<ConfigurationException> {
            analyzers {
                analyzer("a") {
                    on("r1") action {}
                    on("r1") { true } action {}
                }
            }
        }
        assertContains(dupRule.message!!, "r1")

        val dupVar = assertFailsWith<ConfigurationException> {
            analyzers {
                analyzer("a") {
                    variable("v", 1)
                    variable("v", "two")
                }
            }
        }
        assertContains(dupVar.message!!, "v")
    }

    @Test
    fun `rejects rule without action or with duplicate action`() {
        val missingAction = assertFailsWith<ConfigurationException> {
            analyzers {
                analyzer("a") {
                    on("broken") { true }
                }
            }
        }
        assertContains(missingAction.message!!, "broken")

        val dupAction = assertFailsWith<ConfigurationException> {
            analyzers {
                analyzer("a") {
                    val rule = on("r") { true }
                    rule action {}
                    rule action {}
                }
            }
        }
        assertContains(dupAction.message!!, "duplicate")
    }

    @Test
    fun `rejects unsupported variable types and non-finite numbers`() {
        assertFailsWith<ConfigurationException> {
            analyzers {
                analyzer("a") {
                    variable("bad", listOf(1, 2, 3))
                }
            }
        }
        assertFailsWith<ConfigurationException> {
            analyzers {
                analyzer("a") {
                    variable("nan", Double.NaN)
                }
            }
        }
    }
}