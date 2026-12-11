package ru.hse.logs.dsl

import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path

data class PipelineConfig(
    val sources: SourcesConfig,
    val analyzers: AnalyzersConfig,
    val reports: ReportsConfig = ReportsConfig(emptyList()),
) {
    init {
        validateConfiguration(sources, analyzers, reports)
    }
}

fun validateConfiguration(
    sources: SourcesConfig,
    analyzers: AnalyzersConfig,
    reports: ReportsConfig,
) {
    val errors = mutableListOf<String>()

    val analyzersByName = analyzers.analyzers.associateBy { it.name }
    val analyzerVariableNames = analyzers.analyzers.associate { analyzer ->
        analyzer.name to analyzer.variables.map { it.name }.toSet()
    }

    val inputFiles = mutableMapOf<Path, String>()
    for (source in sources.sources) {
        if (source is FileSourceConfig) {
            val inputPath = absolutePath(source.path, "Source '${source.name}'", errors)
            if (inputPath != null) {
                inputFiles.putIfAbsent(inputPath, source.name)
            }
        }
    }

    for (report in reports.reports) {
        val targetAnalyzers = when (val sel = report.analyzers) {
            AnalyzerSelection.All -> analyzers.analyzers.map { it.name }
            is AnalyzerSelection.Names -> {
                sel.names.filter { analyzerName ->
                    val exists = analyzerName in analyzersByName
                    if (!exists) {
                        errors += "Report '${report.name}': unknown analyzer '$analyzerName'"
                    }
                    exists
                }
            }
        }

        if (report.variables is ItemSelection.Names) {
            if (targetAnalyzers.isEmpty() && report.analyzers is AnalyzerSelection.All) {
                errors += "Report '${report.name}': selects variables ${report.variables.names}, but no analyzers are defined"
            }
            for (analyzerName in targetAnalyzers) {
                val declaredVars = analyzerVariableNames.getValue(analyzerName)
                for (varName in report.variables.names) {
                    if (varName !in declaredVars) {
                        errors += "Report '${report.name}': analyzer '$analyzerName' does not declare variable '$varName'"
                    }
                }
            }
        }

        if (report.destination is ReportDestination.File) {
            val reportPath = absolutePath(report.destination.path, "Report '${report.name}'", errors)?.normalize()
            if (reportPath != null) {
                val conflictingSource = inputFiles.entries.firstOrNull { (inputPath, _) ->
                    sameFile(inputPath, reportPath)
                }?.value
                if (conflictingSource != null) {
                    errors += "Report '${report.name}': output file '${report.destination.path}' conflicts with input file of source '$conflictingSource'"
                }
            }
        }
    }

    if (errors.isNotEmpty()) {
        throw ConfigurationException(errors.joinToString(separator = "\n"))
    }
}

private fun absolutePath(rawPath: String, owner: String, errors: MutableList<String>): Path? =
    try {
        Path.of(rawPath).toAbsolutePath()
    } catch (e: InvalidPathException) {
        errors += "$owner: invalid file path '$rawPath' (${e.reason})"
        null
    }
internal fun sameFile(first: Path, second: Path): Boolean =
    when {
        first == second -> true
        Files.exists(first) && Files.exists(second) -> Files.isSameFile(first, second)
        else -> first.normalize() == second.normalize()
    }
