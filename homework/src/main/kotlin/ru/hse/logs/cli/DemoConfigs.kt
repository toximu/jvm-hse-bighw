package ru.hse.logs.cli

import ru.hse.logs.dsl.AnalyzersConfig
import ru.hse.logs.dsl.PipelineConfig
import ru.hse.logs.dsl.ReportsConfig
import ru.hse.logs.dsl.analyzers
import ru.hse.logs.dsl.reports
import ru.hse.logs.dsl.sources
import kotlin.time.Duration.Companion.milliseconds

fun buildDemoConfig(options: CliOptions): PipelineConfig {
    val src = when (options.demo) {
        DemoKind.FILE -> sources {
            file("application") {
                path = options.filePath
                mode = ONCE
                invalid = options.invalidPolicy
            }
        }
        DemoKind.HTTP -> sources {
            http("billing") {
                url = options.url
                poll = options.pollMs.milliseconds
                timeout = options.timeoutMs.milliseconds
                retry {
                    attempts = options.retryAttempts
                    delay = options.retryDelayMs.milliseconds
                }
                maxResponseBytes = options.maxBytes
                invalid = options.invalidPolicy
            }
        }
        DemoKind.COMBINED -> sources {
            file("application") {
                path = options.filePath
                mode = ONCE
                invalid = options.invalidPolicy
            }
            http("billing") {
                url = options.url
                poll = options.pollMs.milliseconds
                timeout = options.timeoutMs.milliseconds
                retry {
                    attempts = options.retryAttempts
                    delay = options.retryDelayMs.milliseconds
                }
                maxResponseBytes = options.maxBytes
                invalid = options.invalidPolicy
            }
        }
        DemoKind.FOLLOW -> sources {
            file("application_tail") {
                path = options.filePath
                mode = FOLLOW
                invalid = options.invalidPolicy
            }
        }
    }

    val proc = buildDemoAnalyzers()
    val rep = buildDemoReports(options)
    return PipelineConfig(src, proc, rep)
}

private fun buildDemoAnalyzers(): AnalyzersConfig = analyzers {
    analyzer("errors") {
        val errorTotal = variable("error_total", 0L)

        on("count-errors") { R.stringOrNull("level") == "ERROR" } action {
            errorTotal.value += 1
            countBy("services", R.stringOrNull("service") ?: "unknown")
        }

        END {
            print("Errors:", errorTotal.value)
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

private fun buildDemoReports(options: CliOptions): ReportsConfig = when (options.demo) {
    DemoKind.FILE -> reports {}
    DemoKind.HTTP, DemoKind.COMBINED -> reports {
        report("statistics") {
            analyzers(ALL)
            every(options.reportEveryMs.milliseconds)
            stderr()
        }
        report("errors_by_service") {
            analyzers("errors")
            variables("error_total")
            counters("services")
            afterEach(options.reportAfter)
            file(options.reportFile)
        }
    }
    DemoKind.FOLLOW -> reports {
        report("live_stats") {
            analyzers(ALL)
            variables(ALL)
            counters(ALL)
            every(options.reportEveryMs.milliseconds)
            stderr()
        }
    }
}