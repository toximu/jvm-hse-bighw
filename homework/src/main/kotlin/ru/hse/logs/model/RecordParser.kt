package ru.hse.logs.model

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull

class RecordParseException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

object RecordParser {
    private val json = Json

    fun parseFields(line: String): Map<String, FieldValue> {
        if (line.isBlank()) {
            throw RecordParseException("Empty or blank line is not a valid JSON object")
        }
        val element = try {
            json.parseToJsonElement(line)
        } catch (e: SerializationException) {
            throw RecordParseException("Invalid JSON: ${e.message}", e)
        }
        return parseFields(element)
    }

    fun parseFields(element: JsonElement): Map<String, FieldValue> {
        val obj = element as? JsonObject
            ?: throw RecordParseException("Expected JSON object, but got ${element::class.simpleName}")

        val result = LinkedHashMap<String, FieldValue>(obj.size)
        for ((key, value) in obj) {
            val primitive = value as? JsonPrimitive
                ?: throw RecordParseException(
                    "Field '$key' must be a scalar or null, nested objects and arrays are not supported"
                )
            result[key] = primitive.toFieldValue(key)
        }
        return result
    }

    fun parseLine(
        line: String,
        sourceName: String,
        recordNumber: Long,
        lineNumber: Long,
    ): LogRecord = LogRecord(
        fields = parseFields(line),
        metadata = RecordMetadata(sourceName = sourceName, recordNumber = recordNumber, lineNumber = lineNumber),
    )

    fun parseElement(
        element: JsonElement,
        sourceName: String,
        recordNumber: Long,
    ): LogRecord = LogRecord(
        fields = parseFields(element),
        metadata = RecordMetadata(sourceName = sourceName, recordNumber = recordNumber, lineNumber = null),
    )

    private fun JsonPrimitive.toFieldValue(fieldName: String): FieldValue {
        if (this is JsonNull) return FieldValue.Null
        if (isString) return FieldValue.Text(content)

        booleanOrNull?.let { return FieldValue.Logical(it) }
        doubleOrNull?.let { number ->
            if (!number.isFinite()) {
                throw RecordParseException("Field '$fieldName' has non-finite number value: $content")
            }
            return FieldValue.Number(number)
        }

        throw RecordParseException("Unsupported JSON primitive in field '$fieldName': $content")
    }
}