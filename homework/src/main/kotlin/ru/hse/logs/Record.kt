package ru.hse.logs

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

sealed interface FieldValue {
    data class Text(val value: String) : FieldValue
    data class Number(val value: Double) : FieldValue
    data class Logical(val value: Boolean) : FieldValue
    data object Null : FieldValue
}

class Record internal constructor(
    private val fields: Map<String, FieldValue>,
    val source: String,
    val number: Long,
    val line: Long?,
) {
    operator fun get(name: String): FieldValue = fields[name] ?: FieldValue.Null

    fun stringOrNull(name: String): String? =
        read(name, "строка") { (it as? FieldValue.Text)?.value }

    fun numberOrNull(name: String): Double? =
        read(name, "число") { (it as? FieldValue.Number)?.value }

    fun booleanOrNull(name: String): Boolean? =
        read(name, "логическое значение") { (it as? FieldValue.Logical)?.value }

    fun string(name: String): String = stringOrNull(name) ?: wrongType(name, "строка", FieldValue.Null)

    fun number(name: String): Double = numberOrNull(name) ?: wrongType(name, "число", FieldValue.Null)

    fun boolean(name: String): Boolean =
        booleanOrNull(name) ?: wrongType(name, "логическое значение", FieldValue.Null)

    private inline fun <T> read(name: String, expected: String, extract: (FieldValue) -> T?): T? {
        val field = this[name]
        return if (field == FieldValue.Null) null else extract(field) ?: wrongType(name, expected, field)
    }

    private fun wrongType(name: String, expected: String, field: FieldValue): Nothing {
        val actual = when (field) {
            is FieldValue.Text -> "строка"
            is FieldValue.Number -> "число"
            is FieldValue.Logical -> "логическое значение"
            FieldValue.Null -> "null или поле отсутствует"
        }
        throw IllegalArgumentException("Поле '$name': ожидается $expected, получено $actual")
    }
}

internal fun parseJson(text: String): JsonElement {
    validateJsonTokens(text)
    return Json.parseToJsonElement(text)
}

internal fun parseFields(element: JsonElement): Map<String, FieldValue> {
    require(element is JsonObject) { "Ожидается JSON-объект" }
    return element.mapValues { (name, value) ->
        require(value is JsonPrimitive) { "Поле '$name': ожидается скалярное значение или null" }
        when {
            value == JsonNull -> FieldValue.Null
            value.isString -> FieldValue.Text(value.content)
            value.content == "true" -> FieldValue.Logical(true)
            value.content == "false" -> FieldValue.Logical(false)
            else -> FieldValue.Number(value.content.toDouble())
        }
    }
}

private val jsonNumber = Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")

private fun validateJsonTokens(text: String) {
    var quoted = false
    var escaped = false
    var tokenStart = -1
    for (index in text.indices) {
        val char = text[index]
        if (quoted) {
            require(char >= ' ') { "Недопустимый управляющий символ на позиции $index" }
            if (escaped) {
                escaped = false
            } else {
                escaped = char == '\\'
                quoted = char != '"'
            }
        } else {
            when (char) {
                '"', '{', '}', '[', ']', ':', ',', ' ', '\t', '\r', '\n' -> {
                    if (tokenStart >= 0) requireJsonLiteral(text, tokenStart, index)
                    tokenStart = -1
                    quoted = char == '"'
                }
                else -> if (tokenStart < 0) tokenStart = index
            }
        }
    }
    if (tokenStart >= 0) requireJsonLiteral(text, tokenStart, text.length)
}

private fun requireJsonLiteral(text: String, start: Int, end: Int) {
    val token = text.substring(start, end)
    require(token == "null" || token == "true" || token == "false" || jsonNumber.matches(token)) {
        "Некорректное JSON-значение на позиции $start"
    }
}

internal fun renderValue(value: Any?): String = when (value) {
    is FieldValue.Text -> value.value
    is FieldValue.Number -> value.value.toString()
    is FieldValue.Logical -> value.value.toString()
    FieldValue.Null, null -> "null"
    else -> value.toString()
}
