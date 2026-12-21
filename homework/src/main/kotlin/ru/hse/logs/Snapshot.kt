package ru.hse.logs

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal fun AnalyzerState.snapshot(report: ReportPlan): JsonObject = buildJsonObject {
    put("report", report.name)
    put("analyzer", spec.name)
    put("processed", processed)
    report.variables?.let { selection ->
        val declared = spec.variables.associateBy { it.name }
        put("variables", buildJsonObject {
            for (name in selection.select(declared.keys)) {
                put(name, scalarJson(get(declared.getValue(name))))
            }
        })
    }
    report.counters?.let { selection ->
        put("counters", buildJsonObject {
            for (name in selection.select(counters.keys)) {
                put(name, buildJsonObject {
                    for ((key, count) in counters[name].orEmpty().toSortedMap()) put(key, count)
                })
            }
        })
    }
}

private fun Selection.select(available: Set<String>): Iterable<String> = when (this) {
    ALL -> available
    is Named -> names
}

private fun scalarJson(value: Any): JsonPrimitive = when (value) {
    is String -> JsonPrimitive(value)
    is Boolean -> JsonPrimitive(value)
    is Double -> if (value.isFinite()) JsonPrimitive(value) else JsonPrimitive(value.toString())
    is Float -> if (value.isFinite()) JsonPrimitive(value) else JsonPrimitive(value.toString())
    is Number -> JsonPrimitive(value)
    else -> error("Ожидается скалярное значение")
}
