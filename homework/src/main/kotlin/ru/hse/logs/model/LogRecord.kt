package ru.hse.logs.model

data class RecordMetadata(
    val sourceName: String,
    val recordNumber: Long,
    val lineNumber: Long? = null,
) {
    init {
        require(sourceName.isNotBlank()) { "Source name must not be blank" }
        require(recordNumber > 0) { "Record number must be positive, got $recordNumber" }
        if (lineNumber != null) {
            require(lineNumber > 0) { "Line number must be positive, got $lineNumber" }
        }
    }
}

class FieldAccessException(
    val fieldName: String,
    val expectedType: String,
    val actualType: String,
) : RuntimeException("Field '$fieldName': expected $expectedType, but was $actualType")

interface RecordAccess {
    operator fun get(name: String): FieldValue

    fun string(name: String): String
    fun number(name: String): Double
    fun boolean(name: String): Boolean

    fun stringOrNull(name: String): String?
    fun numberOrNull(name: String): Double?
    fun booleanOrNull(name: String): Boolean?
}

class LogRecord(
    fields: Map<String, FieldValue>,
    val metadata: RecordMetadata,
) : RecordAccess {
    private val fields: Map<String, FieldValue> = fields.toMap()

    override operator fun get(name: String): FieldValue =
        fields[name] ?: FieldValue.Null

    override fun string(name: String): String =
        stringOrNull(name) ?: throw missingValue(name, expectedType = "String")

    override fun number(name: String): Double =
        numberOrNull(name) ?: throw missingValue(name, expectedType = "Number")

    override fun boolean(name: String): Boolean =
        booleanOrNull(name) ?: throw missingValue(name, expectedType = "Boolean")

    override fun stringOrNull(name: String): String? = when (val value = get(name)) {
        is FieldValue.Text -> value.value
        FieldValue.Null -> null
        else -> throw FieldAccessException(name, expectedType = "String", actualType = value.typeName)
    }

    override fun numberOrNull(name: String): Double? = when (val value = get(name)) {
        is FieldValue.Number -> value.value
        FieldValue.Null -> null
        else -> throw FieldAccessException(name, expectedType = "Number", actualType = value.typeName)
    }

    override fun booleanOrNull(name: String): Boolean? = when (val value = get(name)) {
        is FieldValue.Logical -> value.value
        FieldValue.Null -> null
        else -> throw FieldAccessException(name, expectedType = "Boolean", actualType = value.typeName)
    }

    private fun missingValue(name: String, expectedType: String): FieldAccessException {
        val actual = if (name in fields) "Null" else "missing (Null)"
        return FieldAccessException(name, expectedType = expectedType, actualType = actual)
    }

    override fun equals(other: Any?): Boolean =
        this === other || (other is LogRecord && fields == other.fields && metadata == other.metadata)

    override fun hashCode(): Int = 31 * fields.hashCode() + metadata.hashCode()

    override fun toString(): String = "LogRecord(metadata=$metadata, fields=$fields)"
}