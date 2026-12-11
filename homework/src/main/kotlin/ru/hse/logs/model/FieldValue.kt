package ru.hse.logs.model

sealed interface FieldValue {
    data class Text(val value: String) : FieldValue
    data class Number(val value: Double) : FieldValue
    data class Logical(val value: Boolean) : FieldValue
    data object Null : FieldValue
}

val FieldValue.typeName: String
    get() = when (this) {
        is FieldValue.Text -> "String"
        is FieldValue.Number -> "Number"
        is FieldValue.Logical -> "Boolean"
        FieldValue.Null -> "Null"
    }

fun FieldValue.toDisplayString(): String = when (this) {
    is FieldValue.Text -> value
    is FieldValue.Number -> value.toString()
    is FieldValue.Logical -> value.toString()
    FieldValue.Null -> "null"
}