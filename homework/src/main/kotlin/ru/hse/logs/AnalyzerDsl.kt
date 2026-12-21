package ru.hse.logs

import java.math.BigDecimal
import java.math.BigInteger

class Analyzers internal constructor(internal val specs: List<AnalyzerSpec>)

fun analyzers(block: AnalyzersBuilder.() -> Unit): Analyzers =
    AnalyzersBuilder().apply(block).build()

@LogDsl
class AnalyzersBuilder internal constructor() {
    private val analyzers = mutableListOf<AnalyzerSpec>()

    fun analyzer(name: String, block: AnalyzerBuilder.() -> Unit) {
        analyzers += AnalyzerBuilder().apply(block).build(name)
    }

    internal fun build() = Analyzers(analyzers.toList())
}

class Variable<T : Any> internal constructor(internal val name: String, internal val initial: T)

@LogDsl
class AnalyzerBuilder internal constructor() {
    private val variables = mutableListOf<Variable<*>>()
    private val rules = mutableListOf<RuleBuilder>()
    private val begin = mutableListOf<suspend Actions.() -> Unit>()
    private val end = mutableListOf<suspend Actions.() -> Unit>()

    fun variable(name: String, initial: String): Variable<String> = addVariable(name, initial)

    fun variable(name: String, initial: Boolean): Variable<Boolean> = addVariable(name, initial)

    fun <T : Number> variable(name: String, initial: T): Variable<T> = addVariable(name, initial)

    private fun <T : Any> addVariable(name: String, initial: T): Variable<T> =
        Variable(name, initial).also(variables::add)

    fun BEGIN(block: suspend Actions.() -> Unit) {
        begin += block
    }

    fun END(block: suspend Actions.() -> Unit) {
        end += block
    }

    fun on(name: String, condition: Condition.() -> Boolean = { true }): RuleBuilder =
        RuleBuilder(name, condition).also(rules::add)

    internal fun build(name: String) = AnalyzerSpec(
        name, variables.toList(), rules.map { it.build() }, begin.toList(), end.toList(),
    )
}

@LogDsl
class RuleBuilder internal constructor(
    private val name: String,
    private val condition: Condition.() -> Boolean,
) {
    private val actions = mutableListOf<suspend RecordActions.() -> Unit>()

    infix fun action(block: suspend RecordActions.() -> Unit) {
        actions += block
    }

    internal fun build() = RuleSpec(name, condition, actions.toList())
}

internal data class RuleSpec(
    val name: String,
    val condition: Condition.() -> Boolean,
    val actions: List<suspend RecordActions.() -> Unit>,
)

internal data class AnalyzerSpec(
    val name: String,
    val variables: List<Variable<*>>,
    val rules: List<RuleSpec>,
    val begin: List<suspend Actions.() -> Unit>,
    val end: List<suspend Actions.() -> Unit>,
)

@LogDsl
class Condition internal constructor(val R: Record, private val state: AnalyzerState) {
    val <T : Any> Variable<T>.value: T
        get() = state.get(this)
}

@LogDsl
open class Actions internal constructor(
    private val state: AnalyzerState,
    private val output: Output,
) {
    var <T : Any> Variable<T>.value: T
        get() = state.get(this)
        set(value) = state.set(this, value)

    fun countBy(name: String, key: String) = state.increment(name, key)

    suspend fun print(vararg values: Any?) {
        val line = buildString {
            append(tsv(state.spec.name))
            for (value in values) {
                append('\t')
                append(tsv(renderValue(value)))
            }
        }
        output.line(Stdout, line)
    }

    suspend fun report(name: String) {
        val values = state.counters[name] ?: return
        for ((key, count) in values.toSortedMap()) {
            val line = listOf(state.spec.name, name, key).joinToString("\t", transform = ::tsv)
            output.line(Stdout, "$line\t$count")
        }
    }
}

class RecordActions internal constructor(val R: Record, state: AnalyzerState, output: Output) :
    Actions(state, output)

internal class AnalyzerState(val spec: AnalyzerSpec) {
    private val values = spec.variables.associateWithTo(mutableMapOf()) { it.initial }
    val counters = linkedMapOf<String, MutableMap<String, Long>>()
    var processed = 0L

    @Suppress("UNCHECKED_CAST")
    fun <T : Any> get(variable: Variable<T>): T = values.getValue(variable) as T

    fun <T : Any> set(variable: Variable<T>, value: T) {
        require(variable in values) { "Переменная '${variable.name}' не принадлежит анализатору '${spec.name}'" }
        require(isScalar(value)) { "Переменная '${variable.name}': ожидается скалярное значение" }
        values[variable] = value
    }

    fun increment(name: String, key: String) {
        val counter = counters.getOrPut(name, ::linkedMapOf)
        counter[key] = Math.incrementExact(counter[key] ?: 0L)
    }
}

internal fun isScalar(value: Any): Boolean = when (value) {
    is String, is Boolean, is Byte, is Short, is Int, is Long, is Float, is Double -> true
    else -> value.javaClass == BigInteger::class.java || value.javaClass == BigDecimal::class.java
}

internal fun Analyzers.validate(): List<AnalyzerSpec> {
    validateNames(specs.map { it.name }, "Анализатор")
    for (spec in specs) {
        val label = "Анализатор '${spec.name}'"
        validateNames(spec.variables.map { it.name }, "$label, переменная")
        validateNames(spec.rules.map { it.name }, "$label, правило")
        for (variable in spec.variables) {
            require(isScalar(variable.initial)) { "$label, переменная '${variable.name}': ожидается скалярное значение" }
        }
        for (rule in spec.rules) {
            require(rule.actions.size == 1) { "$label, правило '${rule.name}': нужен ровно один action" }
        }
    }
    return specs
}
