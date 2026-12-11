package ru.hse.logs.source

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import ru.hse.logs.dsl.HttpSourceConfig
import ru.hse.logs.dsl.InvalidPolicy
import ru.hse.logs.model.LogRecord
import ru.hse.logs.model.RecordParseException
import ru.hse.logs.model.RecordParser
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.util.concurrent.CompletionException
import kotlin.coroutines.resumeWithException
import kotlin.time.toJavaDuration

class HttpLogSource(
    private val config: HttpSourceConfig,
    private val externalClient: HttpClient? = null,
    private val warnings: WarningReporter = WarningReporter.STDERR,
) : LogSource {

    override val name: String get() = config.name

    private val json = Json

    override suspend fun read(emit: suspend (LogRecord) -> Unit) {
        val ownsClient = externalClient == null
        val client = externalClient ?: HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .build()

        try {
            var cursor: String? = null
            var recordNumber = 0L

            while (true) {
                currentCoroutineContext().ensureActive()
                val uri = buildPageUri(config.url, cursor)
                val responseBytes = fetchWithRetry(client, uri)

                val page = parsePageEnvelope(responseBytes)

                val validRecords = ArrayList<LogRecord>(page.records.size)
                for ((index, element) in page.records.withIndex()) {
                    try {
                        val parsed = RecordParser.parseElement(
                            element = element,
                            sourceName = config.name,
                            recordNumber = recordNumber + 1,
                        )
                        recordNumber++
                        validRecords += parsed
                    } catch (e: RecordParseException) {
                        when (config.invalid) {
                            InvalidPolicy.FAIL -> throw SourceException(
                                sourceName = config.name,
                                message = "Source '${config.name}', page record[$index]: ${e.message}",
                                cause = e,
                            )
                            InvalidPolicy.SKIP -> warnings.warn(
                                "WARNING [source=${config.name}, pageRecordIndex=$index]: skipped invalid record (${e.message})"
                            )
                        }
                    }
                }

                for (record in validRecords) {
                    emit(record)
                }

                if (page.done) {
                    break
                }
                cursor = page.nextCursor
                delay(config.poll)
            }
        } finally {
            if (ownsClient) {
                runCatching { client.shutdownNow() }
            }
        }
    }

    private suspend fun fetchWithRetry(client: HttpClient, uri: URI): ByteArray {
        val maxAttempts = config.retry.attempts
        var lastRetryableFailure: Throwable? = null

        for (attempt in 0..maxAttempts) {
            currentCoroutineContext().ensureActive()
            try {
                return fetchAttempt(client, uri)
            } catch (e: TimeoutCancellationException) {
                if (!currentCoroutineContext().isActive) throw e
                lastRetryableFailure = e
            } catch (e: CancellationException) {
                throw e
            } catch (e: RetryableHttpException) {
                lastRetryableFailure = e
            } catch (e: HttpTimeoutException) {
                lastRetryableFailure = e
            } catch (e: IOException) {
                lastRetryableFailure = e
            } catch (e: NonRetryableSourceException) {
                throw SourceException(config.name, e.message ?: "HTTP source error", e)
            }

            if (attempt < maxAttempts) {
                delay(config.retry.delay)
            }
        }

        throw SourceException(
            sourceName = config.name,
            message = "Source '${config.name}': HTTP request failed after ${maxAttempts + 1} attempt(s) for $uri: ${lastRetryableFailure?.message}",
            cause = lastRetryableFailure,
        )
    }

    private suspend fun fetchAttempt(client: HttpClient, uri: URI): ByteArray {
        val request = HttpRequest.newBuilder(uri)
            .timeout(config.timeout.toJavaDuration())
            .GET()
            .build()

        return withTimeout(config.timeout) {
            val response = awaitSend(client, request)
            val status = response.statusCode()
            val bodyStream = response.body()
            try {
                when {
                    status == 200 -> {
                        val contentLength = response.headers().firstValueAsLong("Content-Length")
                        if (contentLength.isPresent && contentLength.asLong > config.maxResponseBytes) {
                            throw NonRetryableSourceException(
                                "Source '${config.name}': response Content-Length (${contentLength.asLong}) exceeds maxResponseBytes (${config.maxResponseBytes})"
                            )
                        }
                        readLimitedBytesCancellable(bodyStream, config.maxResponseBytes)
                    }
                    status == 429 || status in 500..599 -> {
                        throw RetryableHttpException("HTTP status $status")
                    }
                    else -> {
                        throw NonRetryableSourceException(
                            "Source '${config.name}': unexpected HTTP status $status from $uri"
                        )
                    }
                }
            } finally {
                runCatching { bodyStream.close() }
            }
        }
    }

    private suspend fun awaitSend(
        client: HttpClient,
        request: HttpRequest,
    ): HttpResponse<InputStream> = suspendCancellableCoroutine { cont ->
        val future = client.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream())
        cont.invokeOnCancellation {
            future.cancel(true)
            future.whenComplete { resp, _ ->
                runCatching { resp?.body()?.close() }
            }
        }
        future.whenComplete { response, error ->
            if (error != null) {
                val unwrapped = (error as? CompletionException)?.cause ?: error
                if (cont.isActive) {
                    cont.resumeWithException(unwrapped)
                }
            } else {
                if (cont.isActive) {
                    cont.resume(response) { _, value, _ ->
                        runCatching { value.body().close() }
                    }
                } else {
                    runCatching { response.body().close() }
                }
            }
        }
    }

    private suspend fun readLimitedBytesCancellable(
        input: InputStream,
        maxBytes: Long,
    ): ByteArray = runInterruptible(Dispatchers.IO) {
        readLimitedBytes(input, maxBytes)
    }

    private fun readLimitedBytes(input: InputStream, maxBytes: Long): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > maxBytes) {
                throw NonRetryableSourceException(
                    "Source '${config.name}': HTTP response exceeded maxResponseBytes ($maxBytes bytes)"
                )
            }
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    private fun parsePageEnvelope(bytes: ByteArray): HttpPage {
        val bodyText = bytes.toString(Charsets.UTF_8)
        val root = try {
            json.parseToJsonElement(bodyText)
        } catch (e: SerializationException) {
            throw SourceException(
                sourceName = config.name,
                message = "Source '${config.name}': invalid JSON in HTTP response envelope",
                cause = e,
            )
        }

        val obj = root as? JsonObject
            ?: throw SourceException(
                sourceName = config.name,
                message = "Source '${config.name}': HTTP response envelope must be a JSON object",
            )

        val recordsArray = obj["records"] as? JsonArray
            ?: throw SourceException(
                sourceName = config.name,
                message = "Source '${config.name}': HTTP response missing array field 'records'",
            )

        val donePrimitive = obj["done"] as? JsonPrimitive
        if (donePrimitive == null || donePrimitive.isString || donePrimitive.booleanOrNull == null) {
            throw SourceException(
                sourceName = config.name,
                message = "Source '${config.name}': HTTP response field 'done' must be a boolean",
            )
        }
        val done = donePrimitive.booleanOrNull!!

        val nextCursorElement = obj["nextCursor"]
        val nextCursor = if (!done) {
            val cursorPrimitive = nextCursorElement as? JsonPrimitive
            if (cursorPrimitive == null || cursorPrimitive is JsonNull || !cursorPrimitive.isString) {
                throw SourceException(
                    sourceName = config.name,
                    message = "Source '${config.name}': HTTP response field 'nextCursor' must be a string when done=false",
                )
            }
            cursorPrimitive.content
        } else {
            if (nextCursorElement != null && nextCursorElement !is JsonNull) {
                val cursorPrimitive = nextCursorElement as? JsonPrimitive
                if (cursorPrimitive == null || !cursorPrimitive.isString) {
                    throw SourceException(
                        sourceName = config.name,
                        message = "Source '${config.name}': HTTP response field 'nextCursor' must be a string or null when done=true",
                    )
                }
                cursorPrimitive.content
            } else {
                null
            }
        }

        return HttpPage(records = recordsArray, nextCursor = nextCursor, done = done)
    }

    private data class HttpPage(
        val records: JsonArray,
        val nextCursor: String?,
        val done: Boolean,
    )

    private class RetryableHttpException(message: String) : RuntimeException(message)
    private class NonRetryableSourceException(message: String) : RuntimeException(message)
}

internal fun buildPageUri(baseUrl: String, cursor: String?): URI {
    if (cursor == null) return URI(baseUrl)
    val encodedCursor = URLEncoder.encode(cursor, Charsets.UTF_8)
    val separator = when {
        baseUrl.endsWith('?') || baseUrl.endsWith('&') -> ""
        '?' in baseUrl -> "&"
        else -> "?"
    }
    return URI("$baseUrl${separator}cursor=$encodedCursor")
}