package ru.hse.logs.engine

import kotlinx.coroutines.CancellationException
import ru.hse.logs.dsl.ActionContext
import ru.hse.logs.dsl.AnalyzerConfig
import ru.hse.logs.dsl.ConditionContext
import ru.hse.logs.dsl.ItemSelection
import ru.hse.logs.dsl.LifecycleContext
import ru.hse.logs.dsl.Variable
import ru.hse.logs.model.FieldValue
import ru.hse.logs.model.LogRecord
import ru.hse.logs.model.RecordAccess
import ru.hse.logs.model.RecordMetadata
import ru.hse.logs.model.toDisplayString

class AnalyzerExecutionException(
    val analyzerName: String,
    val stage: String,
    val recordMetadata: RecordMetadata? = null,
    message: String,
    cause: Throwable,
) : RuntimeException(message, cause)

data class AnalyzerSnapshot(
    val analyzerName: String,
    val processedRecords: Long,
    val variables: Map<String, Any>,
    val counters: Map<String, Map<String, Long>>,
)

class AnalyzerRunner(
    private val config: AnalyzerConfig,
    private val output: OutputSink,
) {
    val name: String get() = config.name

    var processedRecords: Long = 0L
        private set

    private val variableValues: MutableMap<String, Any> = LinkedHashMap<String, Any>().apply {
        for (v in config.variables) {
            put(v.name, v.initialValue)
        }
    }
    private val counters: MutableMap<String, MutableMap<String, Long>> = LinkedHashMap()

    private var activeRecord: RecordAccess? = null

    private val lifecycleContext = LifecycleContextImpl()
    private val conditionContext = ConditionContextImpl()
    private val actionContext = ActionContextImpl()

    fun runBegin() {
        for ((index, block) in config.beginBlocks.withIndex()) {
            try {
                lifecycleContext.block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                throw AnalyzerExecutionException(
                    analyzerName = config.name,
                    stage = "BEGIN#${index + 1}",
                    message = "Analyzer '${config.name}' failed in BEGIN block #${index + 1}: ${e.message}",
                    cause = e,
                )
            }
        }
    }

    fun processRecord(record: LogRecord) {
        activeRecord = record
        try {
            for (rule in config.rules) {
                val matched = if (rule.condition == null) {
                    true
                } else {
                    try {
                        conditionContext.(rule.condition)()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        throw ruleFailure(
                            stage = "rule '${rule.name}' (condition)",
                            metadata = record.metadata,
                            cause = e,
                        )
                    }
                }

                if (matched) {
                    try {
                        actionContext.(rule.action)()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        throw ruleFailure(
                            stage = "rule '${rule.name}' (action)",
                            metadata = record.metadata,
                            cause = e,
                        )
                    }
                }
            }
            processedRecords++
        } finally {
            activeRecord = null
        }
    }

    fun runEnd() {
        for ((index, block) in config.endBlocks.withIndex()) {
            try {
                lifecycleContext.block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                throw AnalyzerExecutionException(
                    analyzerName = config.name,
                    stage = "END#${index + 1}",
                    message = "Analyzer '${config.name}' failed in END block #${index + 1}: ${e.message}",
                    cause = e,
                )
            }
        }
    }

    fun takeSnapshot(
        variableSelection: ItemSelection,
        counterSelection: ItemSelection,
    ): AnalyzerSnapshot {
        val varsCopy: Map<String, Any> = when (variableSelection) {
            ItemSelection.None -> emptyMap()
            ItemSelection.All -> LinkedHashMap(variableValues)
            is ItemSelection.Names -> LinkedHashMap<String, Any>(variableSelection.names.size).apply {
                for (varName in variableSelection.names) {
                    put(varName, variableValues.getValue(varName))
                }
            }
        }

        val countersCopy: Map<String, Map<String, Long>> = when (counterSelection) {
            ItemSelection.None -> emptyMap()
            ItemSelection.All -> LinkedHashMap<String, Map<String, Long>>().apply {
                for (counterName in counters.keys.sorted()) {
                    put(counterName, counters.getValue(counterName).toSortedMap())
                }
            }
            is ItemSelection.Names -> LinkedHashMap<String, Map<String, Long>>(counterSelection.names.size).apply {
                for (counterName in counterSelection.names) {
                    put(counterName, counters[counterName]?.toSortedMap() ?: emptyMap())
                }
            }
        }

        return AnalyzerSnapshot(
            analyzerName = config.name,
            processedRecords = processedRecords,
            variables = varsCopy,
            counters = countersCopy,
        )
    }

    private fun ruleFailure(
        stage: String,
        metadata: RecordMetadata,
        cause: Throwable,
    ): AnalyzerExecutionException {
        val linePart = metadata.lineNumber?.let { ", line $it" } ?: ""
        val message = "Analyzer '${config.name}', $stage failed on source '${metadata.sourceName}', " +
                "record #${metadata.recordNumber}$linePart: ${cause.message}"
        return AnalyzerExecutionException(
            analyzerName = config.name,
            stage = stage,
            recordMetadata = metadata,
            message = message,
            cause = cause,
        )
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T : Any> getVariable(variable: Variable<T>): T {
        check(variable.analyzerName == config.name) {
            "Variable '${variable.name}' belongs to analyzer '${variable.analyzerName}', not '${config.name}'"
        }
        return variableValues.getValue(variable.name) as T
    }

    private fun <T : Any> setVariable(variable: Variable<T>, value: T) {
        check(variable.analyzerName == config.name) {
            "Variable '${variable.name}' belongs to analyzer '${variable.analyzerName}', not '${config.name}'"
        }
        variableValues[variable.name] = value
    }

    private fun incrementCounter(counterName: String, key: String) {
        val map = counters.getOrPut(counterName) { HashMap() }
        map[key] = (map[key] ?: 0L) + 1L
    }

    private fun emitPrint(values: Array<out Any?>) {
        val line = buildString {
            append(config.name)
            for (value in values) {
                append('\t')
                append(formatPrintValue(value))
            }
        }
        output.writeLines(listOf(line))
    }

    private fun emitReport(counterName: String) {
        val counter = counters[counterName]
        if (counter.isNullOrEmpty()) return
        val lines = counter.entries
            .sortedBy { it.key }
            .map { (key, count) -> "${config.name}\t$counterName\t$key\t$count" }
        output.writeLines(lines)
    }

    private fun formatPrintValue(value: Any?): String = when (value) {
        null -> "null"
        is FieldValue -> value.toDisplayString()
        else -> value.toString()
    }

    private inner class LifecycleContextImpl : LifecycleContext {
        override var <T : Any> Variable<T>.value: T
            get() = getVariable(this)
            set(newValue) = setVariable(this, newValue)

        override fun countBy(counterName: String, key: String) = incrementCounter(counterName, key)
        override fun print(vararg values: Any?) = emitPrint(values)
        override fun report(counterName: String) = emitReport(counterName)
    }

    private inner class ConditionContextImpl : ConditionContext {
        override val R: RecordAccess
            get() = activeRecord ?: error("No active record in condition context")

        override val <T : Any> Variable<T>.value: T
            get() = getVariable(this)
    }

    private inner class ActionContextImpl : ActionContext {
        override val R: RecordAccess
            get() = activeRecord ?: error("No active record in action context")

        override var <T : Any> Variable<T>.value: T
            get() = getVariable(this)
            set(newValue) = setVariable(this, newValue)

        override fun countBy(counterName: String, key: String) = incrementCounter(counterName, key)
        override fun print(vararg values: Any?) = emitPrint(values)
        override fun report(counterName: String) = emitReport(counterName)
    }
}