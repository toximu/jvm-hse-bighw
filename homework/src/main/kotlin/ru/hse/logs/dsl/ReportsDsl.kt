package ru.hse.logs.dsl

import kotlin.time.Duration

sealed interface AnalyzerSelection {
    data object All : AnalyzerSelection
    data class Names(val names: List<String>) : AnalyzerSelection
}

sealed interface ItemSelection {
    data object All : ItemSelection
    data class Names(val names: List<String>) : ItemSelection
    data object None : ItemSelection
}

sealed interface ReportTrigger {
    data class Every(val interval: Duration) : ReportTrigger
    data class AfterEach(val recordCount: Long) : ReportTrigger
}

sealed interface ReportDestination {
    data object Stdout : ReportDestination
    data object Stderr : ReportDestination
    data class File(val path: String) : ReportDestination
}

data class ReportConfig(
    val name: String,
    val analyzers: AnalyzerSelection,
    val variables: ItemSelection,
    val counters: ItemSelection,
    val trigger: ReportTrigger,
    val destination: ReportDestination,
)

data class ReportsConfig(
    val reports: List<ReportConfig>,
)

fun reports(block: ReportsBuilder.() -> Unit): ReportsConfig {
    val builder = ReportsBuilder()
    builder.block()
    return builder.build()
}

@LogsDsl
class ReportsBuilder internal constructor() {
    private val collected = mutableListOf<ReportConfig>()
    private val names = mutableSetOf<String>()
    private val errors = mutableListOf<String>()

    fun report(name: String, block: ReportBuilder.() -> Unit) {
        if (name.isBlank()) {
            errors += "Report name must not be blank"
        } else if (!names.add(name)) {
            errors += "Duplicate report name: '$name'"
        }
        val builder = ReportBuilder(name, errors)
        builder.block()
        builder.build()?.let { collected += it }
    }

    internal fun build(): ReportsConfig {
        if (errors.isNotEmpty()) {
            throw ConfigurationException(errors.joinToString(separator = "\n"))
        }
        return ReportsConfig(collected.toList())
    }
}

@LogsDsl
class ReportBuilder internal constructor(
    private val name: String,
    private val errors: MutableList<String>,
) {
    val ALL: AllSelection get() = AllSelection

    private var analyzerSelection: AnalyzerSelection? = null
    private var variableSelection: ItemSelection? = null
    private var counterSelection: ItemSelection? = null
    private var trigger: ReportTrigger? = null
    private var destination: ReportDestination? = null

    private var analyzerCalls = 0
    private var variableCalls = 0
    private var counterCalls = 0
    private var triggerCalls = 0
    private var destinationCalls = 0

    fun analyzers(all: AllSelection) {
        analyzerCalls++
        if (analyzerCalls == 1) {
            analyzerSelection = AnalyzerSelection.All
        }
    }

    fun analyzers(vararg names: String) {
        analyzerCalls++
        if (analyzerCalls == 1) {
            val validated = validateNameList("analyzers", names)
            if (validated != null) {
                analyzerSelection = AnalyzerSelection.Names(validated)
            }
        }
    }

    fun variables(all: AllSelection) {
        variableCalls++
        if (variableCalls == 1) {
            variableSelection = ItemSelection.All
        }
    }

    fun variables(vararg names: String) {
        variableCalls++
        if (variableCalls == 1) {
            val validated = validateNameList("variables", names)
            if (validated != null) {
                variableSelection = ItemSelection.Names(validated)
            }
        }
    }

    fun counters(all: AllSelection) {
        counterCalls++
        if (counterCalls == 1) {
            counterSelection = ItemSelection.All
        }
    }

    fun counters(vararg names: String) {
        counterCalls++
        if (counterCalls == 1) {
            val validated = validateNameList("counters", names)
            if (validated != null) {
                counterSelection = ItemSelection.Names(validated)
            }
        }
    }

    fun every(interval: Duration) {
        triggerCalls++
        if (triggerCalls == 1) {
            if (!interval.isPositiveFinite()) {
                errors += "Report '$name': 'every' interval must be positive and finite, got $interval"
            } else {
                trigger = ReportTrigger.Every(interval)
            }
        }
    }

    fun afterEach(count: Int) = afterEach(count.toLong())

    fun afterEach(count: Long) {
        triggerCalls++
        if (triggerCalls == 1) {
            if (count <= 0L) {
                errors += "Report '$name': 'afterEach' count must be positive, got $count"
            } else {
                trigger = ReportTrigger.AfterEach(count)
            }
        }
    }

    fun stdout() {
        destinationCalls++
        if (destinationCalls == 1) {
            destination = ReportDestination.Stdout
        }
    }

    fun stderr() {
        destinationCalls++
        if (destinationCalls == 1) {
            destination = ReportDestination.Stderr
        }
    }

    fun file(path: String) {
        destinationCalls++
        if (destinationCalls == 1) {
            if (path.isBlank()) {
                errors += "Report '$name': 'file' path must not be blank"
            } else {
                destination = ReportDestination.File(path)
            }
        }
    }

    private fun validateNameList(setting: String, raw: Array<out String>): List<String>? {
        if (raw.isEmpty()) {
            errors += "Report '$name': '$setting' requires at least one name or ALL"
            return null
        }
        val seen = mutableSetOf<String>()
        var ok = true
        for (item in raw) {
            if (item.isBlank()) {
                errors += "Report '$name': '$setting' must not contain blank names"
                ok = false
            } else if (!seen.add(item)) {
                errors += "Report '$name': duplicate name '$item' in '$setting'"
                ok = false
            }
        }
        return if (ok) raw.toList() else null
    }

    internal fun build(): ReportConfig? {
        if (analyzerCalls == 0) {
            errors += "Report '$name': 'analyzers(...)' setting is required"
        } else if (analyzerCalls > 1) {
            errors += "Report '$name': 'analyzers(...)' can only be specified once"
        }

        if (variableCalls > 1) {
            errors += "Report '$name': 'variables(...)' can only be specified once"
        }
        if (counterCalls > 1) {
            errors += "Report '$name': 'counters(...)' can only be specified once"
        }

        if (triggerCalls == 0) {
            errors += "Report '$name': trigger ('every' or 'afterEach') is required"
        } else if (triggerCalls > 1) {
            errors += "Report '$name': only one trigger ('every' or 'afterEach') can be specified"
        }

        if (destinationCalls == 0) {
            errors += "Report '$name': destination ('stdout', 'stderr' or 'file') is required"
        } else if (destinationCalls > 1) {
            errors += "Report '$name': only one destination can be specified"
        }

        val resolvedAnalyzers = analyzerSelection
        val resolvedTrigger = trigger
        val resolvedDestination = destination
        if (analyzerCalls > 1 || variableCalls > 1 || counterCalls > 1 || triggerCalls > 1 || destinationCalls > 1) {
            return null
        }
        if (resolvedAnalyzers == null || resolvedTrigger == null || resolvedDestination == null) {
            return null
        }

        return ReportConfig(
            name = name,
            analyzers = resolvedAnalyzers,
            variables = variableSelection ?: ItemSelection.None,
            counters = counterSelection ?: ItemSelection.None,
            trigger = resolvedTrigger,
            destination = resolvedDestination,
        )
    }
}