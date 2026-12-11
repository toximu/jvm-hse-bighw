package ru.hse.logs.dsl

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

class ReportsDslTest {

    @Test
    fun `builds specification example reports config`() {
        val reporting = reports {
            report("statistics") {
                analyzers(ALL)
                every(10.seconds)
                stderr()
            }
            report("errors_by_service") {
                analyzers("errors")
                counters("services")
                afterEach(1000)
                file("reports/services.txt")
            }
            report("slow_total") {
                analyzers("slow_requests")
                variables("total")
                every(30.seconds)
                file("reports/slow.txt")
            }
        }

        assertEquals(3, reporting.reports.size)

        val stats = reporting.reports[0]
        assertEquals(AnalyzerSelection.All, stats.analyzers)
        assertEquals(ItemSelection.None, stats.variables)
        assertEquals(ItemSelection.None, stats.counters)
        assertEquals(ReportTrigger.Every(10.seconds), stats.trigger)
        assertEquals(ReportDestination.Stderr, stats.destination)

        val byService = reporting.reports[1]
        assertEquals(AnalyzerSelection.Names(listOf("errors")), byService.analyzers)
        assertEquals(ItemSelection.Names(listOf("services")), byService.counters)
        assertEquals(ReportTrigger.AfterEach(1000L), byService.trigger)
        assertEquals(ReportDestination.File("reports/services.txt"), byService.destination)
    }

    @Test
    fun `rejects missing required report settings`() {
        val ex = assertFailsWith<ConfigurationException> {
            reports {
                report("empty") {}
            }
        }
        assertContains(ex.message!!, "analyzers")
        assertContains(ex.message!!, "trigger")
        assertContains(ex.message!!, "destination")
    }

    @Test
    fun `rejects duplicate and conflicting settings`() {
        assertFailsWith<ConfigurationException> {
            reports {
                report("r") {
                    analyzers(ALL)
                    analyzers("a")
                    every(1.seconds)
                    stdout()
                }
            }
        }
        assertFailsWith<ConfigurationException> {
            reports {
                report("r") {
                    analyzers("a")
                    variables("x")
                    variables(ALL)
                    every(1.seconds)
                    stdout()
                }
            }
        }
        assertFailsWith<ConfigurationException> {
            reports {
                report("r") {
                    analyzers("a")
                    every(1.seconds)
                    afterEach(10)
                    stdout()
                }
            }
        }
        assertFailsWith<ConfigurationException> {
            reports {
                report("r") {
                    analyzers("a")
                    every(1.seconds)
                    stdout()
                    stderr()
                }
            }
        }
    }

    @Test
    fun `rejects invalid triggers, empty name lists, and duplicate report names`() {
        assertFailsWith<ConfigurationException> {
            reports {
                report("r") {
                    analyzers()
                    every(Duration.INFINITE)
                    stdout()
                }
            }
        }
        assertFailsWith<ConfigurationException> {
            reports {
                report("r") {
                    analyzers("a")
                    afterEach(0)
                    file("  ")
                }
            }
        }
        assertFailsWith<ConfigurationException> {
            reports {
                report("dup") {
                    analyzers(ALL)
                    every(1.seconds)
                    stdout()
                }
                report("dup") {
                    analyzers(ALL)
                    every(2.seconds)
                    stderr()
                }
            }
        }
    }
}