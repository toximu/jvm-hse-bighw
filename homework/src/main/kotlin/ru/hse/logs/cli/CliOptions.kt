package ru.hse.logs.cli

import ru.hse.logs.dsl.InvalidPolicy

enum class DemoKind(val cliName: String) {
    FILE("file"),
    HTTP("http"),
    COMBINED("combined"),
    FOLLOW("follow"),
}

data class CliOptions(
    val help: Boolean = false,
    val demo: DemoKind = DemoKind.FILE,
    val filePath: String = "homework/examples/application.ndjson",
    val url: String = "http://127.0.0.1:8080/logs",
    val invalidPolicy: InvalidPolicy = InvalidPolicy.FAIL,
    val pollMs: Long = 500L,
    val timeoutMs: Long = 3000L,
    val retryAttempts: Int = 2,
    val retryDelayMs: Long = 500L,
    val maxBytes: Long = 1_048_576L,
    val reportFile: String = "homework/build/demo-reports/services.txt",
    val reportEveryMs: Long = 2000L,
    val reportAfter: Long = 2L,
)

fun usageText(): String = """
    Потоковый анализатор логов (AWK-стиль DSL).
    Запуск: ./gradlew :homework:run --args='[ПАРАМЕТРЫ]'

    Параметры (также можно задать через переменные окружения):
      --help                   показать эту справку
      --demo NAME              file | http | combined | follow (по умолчанию file; env: LOGS_DEMO)
      --file PATH              путь к файлу логов (homework/examples/application.ndjson; env: LOGS_FILE)
      --url URL                адрес HTTP-источника (http://127.0.0.1:8080/logs; env: LOGS_URL)
      --invalid POLICY         fail | skip для битых записей (fail; env: LOGS_INVALID)
      --poll-ms N              интервал опроса HTTP в мс (500; env: LOGS_POLL_MS)
      --timeout-ms N           тайм-аут HTTP-запроса в мс (3000; env: LOGS_TIMEOUT_MS)
      --retry-attempts N       число повторов HTTP при сбое (2; env: LOGS_RETRY_ATTEMPTS)
      --retry-delay-ms N       пауза перед повтором HTTP в мс (500; env: LOGS_RETRY_DELAY_MS)
      --max-bytes N            лимит размера HTTP-ответа в байтах (1048576; env: LOGS_MAX_BYTES)
      --report-file PATH       файл для настраиваемых отчётов (homework/build/demo-reports/services.txt; env: LOGS_REPORT_FILE)
      --report-every-ms N      интервал периодического отчёта в мс (2000; env: LOGS_REPORT_EVERY_MS)
      --report-after N         шаг отчёта afterEach по числу записей (2; env: LOGS_REPORT_AFTER)
""".trimIndent()

fun parseCliOptions(
    args: Array<String>,
    env: Map<String, String> = System.getenv(),
): CliOptions {
    if (args.any { it == "--help" || it == "-h" }) {
        require(args.size == 1) { "--help нельзя сочетать с другими аргументами" }
        return CliOptions(help = true)
    }

    val supported = setOf(
        "demo", "file", "url", "invalid",
        "poll-ms", "timeout-ms", "retry-attempts", "retry-delay-ms",
        "max-bytes", "report-file", "report-every-ms", "report-after",
    )

    val cliValues = mutableMapOf<String, String>()
    var i = 0
    while (i < args.size) {
        val key = args[i]
        require(key.startsWith("--") && key.drop(2) in supported) {
            "Неизвестный параметр: $key (см. --help)"
        }
        require(i + 1 < args.size) {
            "Для параметра $key ожидается значение"
        }
        val name = key.drop(2)
        val value = args[i + 1]
        require(cliValues.put(name, value) == null) {
            "Параметр --$name указан повторно"
        }
        i += 2
    }

    fun get(cliName: String, envName: String): String? =
        cliValues[cliName] ?: env[envName]?.takeIf { it.isNotBlank() }

    fun parseLong(cliName: String, envName: String, default: Long, min: Long): Long {
        val raw = get(cliName, envName) ?: return default
        val parsed = raw.toLongOrNull()
            ?: throw IllegalArgumentException("Параметр --$cliName ($envName) должен быть целым числом, получено '$raw'")
        require(parsed >= min) {
            "Параметр --$cliName ($envName) должен быть >= $min, получено $parsed"
        }
        return parsed
    }

    fun parseInt(cliName: String, envName: String, default: Int, min: Int): Int {
        val raw = get(cliName, envName) ?: return default
        val parsed = raw.toIntOrNull()
            ?: throw IllegalArgumentException("Параметр --$cliName ($envName) должен быть целым числом, получено '$raw'")
        require(parsed >= min) {
            "Параметр --$cliName ($envName) должен быть >= $min, получено $parsed"
        }
        return parsed
    }

    val demoRaw = get("demo", "LOGS_DEMO") ?: DemoKind.FILE.cliName
    val demo = DemoKind.entries.find { it.cliName == demoRaw.lowercase() }
        ?: throw IllegalArgumentException("Неизвестное демо '$demoRaw' (доступны: file, http, combined, follow)")

    val invalidRaw = get("invalid", "LOGS_INVALID") ?: "fail"
    val invalidPolicy = when (invalidRaw.lowercase()) {
        "fail" -> InvalidPolicy.FAIL
        "skip" -> InvalidPolicy.SKIP
        else -> throw IllegalArgumentException("Неизвестная политика --invalid: '$invalidRaw' (ожидается fail или skip)")
    }

    val defaults = CliOptions()
    return CliOptions(
        help = false,
        demo = demo,
        filePath = get("file", "LOGS_FILE") ?: defaults.filePath,
        url = get("url", "LOGS_URL") ?: defaults.url,
        invalidPolicy = invalidPolicy,
        pollMs = parseLong("poll-ms", "LOGS_POLL_MS", defaults.pollMs, min = 1L),
        timeoutMs = parseLong("timeout-ms", "LOGS_TIMEOUT_MS", defaults.timeoutMs, min = 1L),
        retryAttempts = parseInt("retry-attempts", "LOGS_RETRY_ATTEMPTS", defaults.retryAttempts, min = 0),
        retryDelayMs = parseLong("retry-delay-ms", "LOGS_RETRY_DELAY_MS", defaults.retryDelayMs, min = 1L),
        maxBytes = parseLong("max-bytes", "LOGS_MAX_BYTES", defaults.maxBytes, min = 1L),
        reportFile = get("report-file", "LOGS_REPORT_FILE") ?: defaults.reportFile,
        reportEveryMs = parseLong("report-every-ms", "LOGS_REPORT_EVERY_MS", defaults.reportEveryMs, min = 1L),
        reportAfter = parseLong("report-after", "LOGS_REPORT_AFTER", defaults.reportAfter, min = 1L),
    )
}