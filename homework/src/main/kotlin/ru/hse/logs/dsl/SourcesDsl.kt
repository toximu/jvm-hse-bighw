package ru.hse.logs.dsl

import java.net.URI
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

sealed interface SourceConfig {
    val name: String
    val invalid: InvalidPolicy
}

data class FileSourceConfig(
    override val name: String,
    val path: String,
    val mode: FileMode,
    override val invalid: InvalidPolicy,
) : SourceConfig

data class RetryConfig(
    val attempts: Int,
    val delay: Duration,
)

data class HttpSourceConfig(
    override val name: String,
    val url: String,
    val poll: Duration,
    val timeout: Duration,
    val retry: RetryConfig,
    val maxResponseBytes: Long,
    override val invalid: InvalidPolicy,
) : SourceConfig

data class SourcesConfig(
    val sources: List<SourceConfig>,
)

fun sources(block: SourcesBuilder.() -> Unit): SourcesConfig {
    val builder = SourcesBuilder()
    builder.block()
    return builder.build()
}

@LogsDsl
class SourcesBuilder internal constructor() {
    private val collected = mutableListOf<SourceConfig>()
    private val names = mutableSetOf<String>()
    private val errors = mutableListOf<String>()

    fun file(name: String, block: FileSourceBuilder.() -> Unit) {
        registerName("file", name)
        val builder = FileSourceBuilder(name)
        builder.block()
        builder.build(errors)?.let { collected += it }
    }

    fun http(name: String, block: HttpSourceBuilder.() -> Unit) {
        registerName("http", name)
        val builder = HttpSourceBuilder(name)
        builder.block()
        builder.build(errors)?.let { collected += it }
    }

    private fun registerName(kind: String, name: String) {
        if (name.isBlank()) {
            errors += "Source ($kind) name must not be blank"
        } else if (!names.add(name)) {
            errors += "Duplicate source name: '$name'"
        }
    }

    internal fun build(): SourcesConfig {
        if (errors.isNotEmpty()) {
            throw ConfigurationException(errors.joinToString(separator = "\n"))
        }
        return SourcesConfig(collected.toList())
    }
}

@LogsDsl
class FileSourceBuilder internal constructor(private val name: String) {
    val ONCE: FileMode get() = FileMode.ONCE
    val FOLLOW: FileMode get() = FileMode.FOLLOW
    val FAIL: InvalidPolicy get() = InvalidPolicy.FAIL
    val SKIP: InvalidPolicy get() = InvalidPolicy.SKIP

    var path: String? = null
    var mode: FileMode = FileMode.ONCE
    var invalid: InvalidPolicy = InvalidPolicy.FAIL

    internal fun build(errors: MutableList<String>): FileSourceConfig? {
        val resolvedPath = path
        if (resolvedPath == null) {
            errors += "Source '$name': parameter 'path' is required"
            return null
        }
        if (resolvedPath.isBlank()) {
            errors += "Source '$name': parameter 'path' must not be blank"
            return null
        }
        return FileSourceConfig(
            name = name,
            path = resolvedPath,
            mode = mode,
            invalid = invalid,
        )
    }
}

@LogsDsl
class HttpSourceBuilder internal constructor(private val name: String) {
    val FAIL: InvalidPolicy get() = InvalidPolicy.FAIL
    val SKIP: InvalidPolicy get() = InvalidPolicy.SKIP

    var url: String? = null
    var poll: Duration = 1.seconds
    var timeout: Duration = 5.seconds
    var maxResponseBytes: Long = 1_048_576L
    var invalid: InvalidPolicy = InvalidPolicy.FAIL

    private var retryConfig: RetryConfig = RetryConfig(attempts = 0, delay = 1.seconds)
    private var retryConfigured = false
    private var duplicateRetry = false

    fun retry(block: RetryBuilder.() -> Unit) {
        if (retryConfigured) {
            duplicateRetry = true
            return
        }
        retryConfigured = true
        val builder = RetryBuilder()
        builder.block()
        retryConfig = builder.build()
    }

    internal fun build(errors: MutableList<String>): HttpSourceConfig? {
        var valid = true

        val resolvedUrl = url
        if (resolvedUrl == null) {
            errors += "Source '$name': parameter 'url' is required"
            valid = false
        } else {
            validateUrl(resolvedUrl)?.let { reason ->
                errors += "Source '$name': invalid parameter 'url' ($reason)"
                valid = false
            }
        }

        if (!poll.isPositiveFinite()) {
            errors += "Source '$name': parameter 'poll' must be positive and finite, got $poll"
            valid = false
        }
        if (!timeout.isPositiveFinite()) {
            errors += "Source '$name': parameter 'timeout' must be positive and finite, got $timeout"
            valid = false
        }
        if (maxResponseBytes <= 0L) {
            errors += "Source '$name': parameter 'maxResponseBytes' must be positive, got $maxResponseBytes"
            valid = false
        }
        if (duplicateRetry) {
            errors += "Source '$name': duplicate 'retry' block"
            valid = false
        }
        if (retryConfig.attempts < 0) {
            errors += "Source '$name': parameter 'retry.attempts' must be non-negative, got ${retryConfig.attempts}"
            valid = false
        }
        if (!retryConfig.delay.isPositiveFinite()) {
            errors += "Source '$name': parameter 'retry.delay' must be positive and finite, got ${retryConfig.delay}"
            valid = false
        }

        if (!valid || resolvedUrl == null) return null

        return HttpSourceConfig(
            name = name,
            url = resolvedUrl,
            poll = poll,
            timeout = timeout,
            retry = retryConfig,
            maxResponseBytes = maxResponseBytes,
            invalid = invalid,
        )
    }

    private fun validateUrl(rawUrl: String): String? {
        if (rawUrl.isBlank()) return "must not be blank"
        val uri = try {
            URI(rawUrl)
        } catch (e: Exception) {
            return e.message ?: "malformed URI"
        }
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") {
            return "scheme must be http or https, got '${uri.scheme}'"
        }
        if (uri.host.isNullOrBlank()) {
            return "host is missing"
        }
        if (uri.port != -1 && uri.port !in 1..65535) {
            return "port out of range: ${uri.port}"
        }
        if (uri.rawFragment != null) {
            return "URL fragment is not supported"
        }
        try {
            uri.toURL()
        } catch (e: Exception) {
            return e.message ?: "invalid URL"
        }
        return null
    }
}

@LogsDsl
class RetryBuilder internal constructor() {
    var attempts: Int = 0
    var delay: Duration = 1.seconds

    internal fun build(): RetryConfig = RetryConfig(attempts = attempts, delay = delay)
}

internal fun Duration.isPositiveFinite(): Boolean =
    this > Duration.ZERO && isFinite()