package ru.hse.logs.dsl

import java.nio.file.Files
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.seconds

class PipelineConfigTest {

    @Test
    fun `validates matching cross-references and allows multiple reports to share one output file`() {
        val src = sources {
            file("app") { path = "logs/app.log" }
        }
        val proc = analyzers {
            analyzer("errors") {
                variable("total", 0L)
                on("all") action { countBy("services", "billing") }
            }
        }
        val rep = reports {
            report("r1") {
                analyzers("errors")
                variables("total")
                counters("services")
                every(5.seconds)
                file("reports/shared.txt")
            }
            report("r2") {
                analyzers(ALL)
                afterEach(10)
                file("reports/shared.txt")
            }
        }

        PipelineConfig(src, proc, rep)
    }

    @Test
    fun `rejects unknown analyzer in report`() {
        val ex = assertFailsWith<ConfigurationException> {
            PipelineConfig(
                sources = sources {},
                analyzers = analyzers { analyzer("errors") {} },
                reports = reports {
                    report("r") {
                        analyzers("missing")
                        every(1.seconds)
                        stdout()
                    }
                },
            )
        }
        assertContains(ex.message!!, "missing")
    }

    @Test
    fun `rejects unknown variable in report for explicit and ALL analyzers`() {
        val ex1 = assertFailsWith<ConfigurationException> {
            PipelineConfig(
                sources = sources {},
                analyzers = analyzers {
                    analyzer("errors") { variable("total", 0L) }
                },
                reports = reports {
                    report("r") {
                        analyzers("errors")
                        variables("unknownVar")
                        every(1.seconds)
                        stdout()
                    }
                },
            )
        }
        assertContains(ex1.message!!, "unknownVar")
        assertContains(ex1.message!!, "errors")

        val ex2 = assertFailsWith<ConfigurationException> {
            PipelineConfig(
                sources = sources {},
                analyzers = analyzers {
                    analyzer("a1") { variable("total", 0L) }
                    analyzer("a2") {}
                },
                reports = reports {
                    report("r") {
                        analyzers(ALL)
                        variables("total")
                        every(1.seconds)
                        stdout()
                    }
                },
            )
        }
        assertContains(ex2.message!!, "a2")
        assertContains(ex2.message!!, "total")
    }

    @Test
    fun `rejects report output file conflicting with input file even with relative path differences`() {
        val ex = assertFailsWith<ConfigurationException> {
            PipelineConfig(
                sources = sources {
                    file("app") { path = "logs/app.log" }
                },
                analyzers = analyzers { analyzer("a") {} },
                reports = reports {
                    report("r") {
                        analyzers(ALL)
                        every(1.seconds)
                        file("./logs/../logs/app.log")
                    }
                },
            )
        }
        assertContains(ex.message!!, "app")
        assertContains(ex.message!!, "r")
    }

    @Test
    fun `rejects symbolic and hard links to the input as report outputs`(@TempDir dir: Path) {
        val input = Files.writeString(dir.resolve("input.ndjson"), "{}")
        val symbolic = Files.createSymbolicLink(dir.resolve("symbolic.txt"), input.fileName)
        val hard = Files.createLink(dir.resolve("hard.txt"), input)

        for (alias in listOf(symbolic, hard)) {
            val failure = assertFailsWith<ConfigurationException> {
                PipelineConfig(
                    sources = sources { file("app") { path = input.toString() } },
                    analyzers = analyzers { analyzer("a") {} },
                    reports = reports {
                        report("r") {
                            analyzers(ALL)
                            afterEach(1)
                            file(alias.toString())
                        }
                    },
                )
            }
            assertContains(failure.message!!, "conflicts with input file")
        }
    }
}
