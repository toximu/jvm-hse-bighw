package ru.hse.logs.dsl

import ru.hse.logs.model.RecordAccess

class Variable<T : Any> internal constructor(
    val name: String,
    val initialValue: T,
    val analyzerName: String,
) {
    override fun toString(): String = "Variable(analyzer='$analyzerName', name='$name', initialValue=$initialValue)"
}

data class RuleConfig(
    val name: String,
    val condition: (ConditionContext.() -> Boolean)?,
    val action: ActionContext.() -> Unit,
)

data class AnalyzerConfig(
    val name: String,
    val variables: List<Variable<*>>,
    val beginBlocks: List<LifecycleContext.() -> Unit>,
    val rules: List<RuleConfig>,
    val endBlocks: List<LifecycleContext.() -> Unit>,
)

data class AnalyzersConfig(
    val analyzers: List<AnalyzerConfig>,
)

@LogsDsl
interface LifecycleContext {
    var <T : Any> Variable<T>.value: T

    fun countBy(counterName: String, key: String)
    fun print(vararg values: Any?)
    fun report(counterName: String)
}

@LogsDsl
interface ConditionContext {
    val R: RecordAccess
    val <T : Any> Variable<T>.value: T

    @Deprecated("print is not available inside rule conditions", level = DeprecationLevel.ERROR)
    fun print(vararg values: Any?): Nothing = error("print is not available inside rule conditions")
}

@LogsDsl
interface ActionContext {
    val R: RecordAccess
    var <T : Any> Variable<T>.value: T

    fun countBy(counterName: String, key: String)
    fun print(vararg values: Any?)
    fun report(counterName: String)
}

fun analyzers(block: AnalyzersBuilder.() -> Unit): AnalyzersConfig {
    val builder = AnalyzersBuilder()
    builder.block()
    return builder.build()
}

@LogsDsl
class AnalyzersBuilder internal constructor() {
    private val collected = mutableListOf<AnalyzerConfig>()
    private val names = mutableSetOf<String>()
    private val errors = mutableListOf<String>()

    fun analyzer(name: String, block: AnalyzerBuilder.() -> Unit) {
        if (name.isBlank()) {
            errors += "Analyzer name must not be blank"
        } else if (!names.add(name)) {
            errors += "Duplicate analyzer name: '$name'"
        }
        val builder = AnalyzerBuilder(name, errors)
        builder.block()
        collected += builder.build()
    }

    internal fun build(): AnalyzersConfig {
        if (errors.isNotEmpty()) {
            throw ConfigurationException(errors.joinToString(separator = "\n"))
        }
        return AnalyzersConfig(collected.toList())
    }
}

@LogsDsl
class AnalyzerBuilder internal constructor(
    internal val name: String,
    private val errors: MutableList<String>,
) {
    private val variables = mutableListOf<Variable<*>>()
    private val variableNames = mutableSetOf<String>()
    private val beginBlocks = mutableListOf<LifecycleContext.() -> Unit>()
    private val pendingRules = mutableListOf<PendingRule>()
    private val ruleNames = mutableSetOf<String>()
    private val endBlocks = mutableListOf<LifecycleContext.() -> Unit>()

    fun <T : Any> variable(name: String, initialValue: T): Variable<T> {
        if (name.isBlank()) {
            errors += "Analyzer '${this.name}': variable name must not be blank"
        } else if (!variableNames.add(name)) {
            errors += "Analyzer '${this.name}': duplicate variable name '$name'"
        }
        validateInitialValue(name, initialValue)
        val variable = Variable(name = name, initialValue = initialValue, analyzerName = this.name)
        variables += variable
        return variable
    }

    fun BEGIN(block: LifecycleContext.() -> Unit) {
        beginBlocks += block
    }

    fun END(block: LifecycleContext.() -> Unit) {
        endBlocks += block
    }

    fun on(name: String): PendingRule = registerRule(name, condition = null)

    fun on(name: String, condition: ConditionContext.() -> Boolean): PendingRule =
        registerRule(name, condition = condition)

    private fun registerRule(name: String, condition: (ConditionContext.() -> Boolean)?): PendingRule {
        if (name.isBlank()) {
            errors += "Analyzer '${this.name}': rule name must not be blank"
        } else if (!ruleNames.add(name)) {
            errors += "Analyzer '${this.name}': duplicate rule name '$name'"
        }
        val pending = PendingRule(name = name, condition = condition, analyzerName = this.name)
        pendingRules += pending
        return pending
    }

    private fun validateInitialValue(varName: String, initialValue: Any) {
        when (initialValue) {
            is String, is Boolean, is Int, is Long -> Unit
            is Double -> if (!initialValue.isFinite()) {
                errors += "Analyzer '$name', variable '$varName': initial Double value must be finite"
            }
            is Float -> if (!initialValue.isFinite()) {
                errors += "Analyzer '$name', variable '$varName': initial Float value must be finite"
            }
            else -> errors += "Analyzer '$name', variable '$varName': unsupported variable type ${initialValue::class.simpleName}"
        }
    }

    internal fun build(): AnalyzerConfig {
        val rules = pendingRules.mapNotNull { it.build(errors) }
        return AnalyzerConfig(
            name = name,
            variables = variables.toList(),
            beginBlocks = beginBlocks.toList(),
            rules = rules,
            endBlocks = endBlocks.toList(),
        )
    }
}

@LogsDsl
class PendingRule internal constructor(
    private val name: String,
    private val condition: (ConditionContext.() -> Boolean)?,
    private val analyzerName: String,
) {
    private var actionBlock: (ActionContext.() -> Unit)? = null
    private var duplicateAction = false

    infix fun action(block: ActionContext.() -> Unit) {
        if (actionBlock != null) {
            duplicateAction = true
            return
        }
        actionBlock = block
    }

    internal fun build(errors: MutableList<String>): RuleConfig? {
        if (duplicateAction) {
            errors += "Analyzer '$analyzerName', rule '$name': duplicate 'action' block"
        }
        val action = actionBlock
        if (action == null) {
            errors += "Analyzer '$analyzerName', rule '$name': missing 'action' block"
            return null
        }
        return RuleConfig(name = name, condition = condition, action = action)
    }
}