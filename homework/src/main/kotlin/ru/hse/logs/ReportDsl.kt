package ru.hse.logs

import java.nio.file.Path
import kotlin.time.Duration

sealed interface Selection
data object ALL : Selection
internal data class Named(val names: List<String>) : Selection

class Reports internal constructor(internal val specs: List<ReportSpec>)

fun reports(block: ReportsBuilder.() -> Unit): Reports =
    ReportsBuilder().apply(block).build()

@LogDsl
class ReportsBuilder internal constructor() {
    private val reports = mutableListOf<ReportSpec>()

    fun report(name: String, block: ReportBuilder.() -> Unit) {
        reports += ReportBuilder().apply(block).build(name)
    }

    internal fun build() = Reports(reports.toList())
}

@LogDsl
class ReportBuilder internal constructor() {
    private val analyzers = mutableListOf<Selection>()
    private val variables = mutableListOf<Selection>()
    private val counters = mutableListOf<Selection>()
    private val triggers = mutableListOf<Trigger>()
    private val destinations = mutableListOf<DestinationSpec>()

    fun analyzers(all: ALL) {
        analyzers += all
    }

    fun analyzers(vararg names: String) {
        analyzers += Named(names.distinct())
    }

    fun variables(all: ALL) {
        variables += all
    }

    fun variables(vararg names: String) {
        variables += Named(names.distinct())
    }

    fun counters(all: ALL) {
        counters += all
    }

    fun counters(vararg names: String) {
        counters += Named(names.distinct())
    }

    fun every(duration: Duration) {
        triggers += Every(duration)
    }

    fun afterEach(n: Int) {
        triggers += AfterEach(n)
    }

    fun stdout() {
        destinations += Stdout
    }

    fun stderr() {
        destinations += Stderr
    }

    fun file(path: String) {
        destinations += ReportPath(path)
    }

    internal fun build(name: String) = ReportSpec(
        name, analyzers.toList(), variables.toList(), counters.toList(), triggers.toList(), destinations.toList(),
    )
}

internal sealed interface Trigger
internal data class Every(val duration: Duration) : Trigger
internal data class AfterEach(val count: Int) : Trigger

internal sealed interface DestinationSpec
internal data class ReportPath(val value: String) : DestinationSpec
internal sealed interface Destination : DestinationSpec
internal data object Stdout : Destination
internal data object Stderr : Destination
internal data class ReportFile(val path: Path) : Destination

internal data class ReportSpec(
    val name: String,
    val analyzers: List<Selection>,
    val variables: List<Selection>,
    val counters: List<Selection>,
    val triggers: List<Trigger>,
    val destinations: List<DestinationSpec>,
)

internal data class ReportPlan(
    val name: String,
    val analyzers: List<String>,
    val variables: Selection?,
    val counters: Selection?,
    val trigger: Trigger,
    val destination: Destination,
)

internal fun Reports.validate(analyzers: List<AnalyzerSpec>, inputs: List<FileInput>): List<ReportPlan> {
    validateNames(specs.map { it.name }, "Отчёт")
    val knownAnalyzers = analyzers.associateBy { it.name }
    val reportFiles = mutableListOf<ReportFile>()
    return specs.map { spec ->
        val label = "Отчёт '${spec.name}'"
        require(spec.analyzers.size == 1) { "$label: требуется ровно одна настройка analyzers" }
        require(spec.variables.size <= 1) { "$label: настройка variables повторяется" }
        require(spec.counters.size <= 1) { "$label: настройка counters повторяется" }
        require(spec.triggers.size == 1) { "$label: требуется ровно одно условие every или afterEach" }
        require(spec.destinations.size == 1) { "$label: требуется ровно один получатель" }
        val analyzerNames = when (val selection = spec.analyzers.single()) {
            ALL -> knownAnalyzers.keys.toList()
            is Named -> selection.namesFor("$label, analyzers")
        }
        val variables = spec.variables.singleOrNull()
        val counters = spec.counters.singleOrNull()
        val variableNames = (variables as? Named)?.namesFor("$label, variables").orEmpty()
        (counters as? Named)?.namesFor("$label, counters")
        for (name in analyzerNames) {
            val analyzer = requireNotNull(knownAnalyzers[name]) { "$label: неизвестный анализатор '$name'" }
            val declared = analyzer.variables.mapTo(mutableSetOf()) { it.name }
            for (variable in variableNames) {
                require(variable in declared) { "$label: у анализатора '$name' нет переменной '$variable'" }
            }
        }
        val trigger = spec.triggers.single()
        when (trigger) {
            is Every -> requirePositiveInterval(trigger.duration, "$label, every")
            is AfterEach -> require(trigger.count > 0) { "$label, afterEach: требуется положительное число" }
        }
        val destination = when (val dest = spec.destinations.single()) {
            is Destination -> dest
            is ReportPath -> {
                val path = configuredPath(dest.value, "$label, file")
                val input = inputs.firstOrNull { samePath(path, it.path) }
                require(input == null) { "$label: файл '$path' совпадает с файлом источника '${input?.name}'" }
                reportFiles.firstOrNull { samePath(path, it.path) }
                    ?: ReportFile(path).also(reportFiles::add)
            }
        }
        ReportPlan(spec.name, analyzerNames, variables, counters, trigger, destination)
    }
}

private fun Named.namesFor(label: String): List<String> {
    require(names.isNotEmpty()) { "$label: требуется непустой список имён" }
    validateNames(names, label)
    return names
}
