package ru.hse.logs.dsl

@DslMarker
@Target(AnnotationTarget.CLASS, AnnotationTarget.TYPE)
annotation class LogsDsl

enum class FileMode {
    ONCE,
    FOLLOW,
}

enum class InvalidPolicy {
    FAIL,
    SKIP,
}

data object AllSelection

class ConfigurationException(
    message: String,
    cause: Throwable? = null,
) : IllegalArgumentException(message, cause)