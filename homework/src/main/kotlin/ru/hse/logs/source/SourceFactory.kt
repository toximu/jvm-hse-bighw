package ru.hse.logs.source

import ru.hse.logs.dsl.FileSourceConfig
import ru.hse.logs.dsl.HttpSourceConfig
import ru.hse.logs.dsl.SourceConfig

object SourceFactory {
    fun create(
        config: SourceConfig,
        warnings: WarningReporter = WarningReporter.STDERR,
    ): LogSource = when (config) {
        is FileSourceConfig -> FileLogSource(config, warnings = warnings)
        is HttpSourceConfig -> HttpLogSource(config, warnings = warnings)
    }
}