package ru.hse.logs.engine

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import ru.hse.logs.dsl.AnalyzerSelection
import ru.hse.logs.dsl.PipelineConfig
import ru.hse.logs.dsl.ReportConfig
import ru.hse.logs.dsl.ReportTrigger
import ru.hse.logs.dsl.SourceConfig
import ru.hse.logs.dsl.validateConfiguration
import ru.hse.logs.model.LogRecord
import ru.hse.logs.source.LogSource
import ru.hse.logs.source.SourceFactory
import ru.hse.logs.source.WarningReporter

class LogPipeline(
    private val config: PipelineConfig,
    private val stdout: OutputSink = StreamOutputSink(System.out, name = "stdout"),
    private val stderr: OutputSink = StreamOutputSink(System.err, name = "stderr"),
    private val warnings: WarningReporter = WarningReporter.STDERR,
    private val channelCapacity: Int = 64,
    private val reportQueueCapacity: Int = 16,
    private val sourceFactory: (SourceConfig) -> LogSource = { SourceFactory.create(it, warnings) },
) {
    init {
        require(channelCapacity >= 0) { "channelCapacity must be non-negative, got $channelCapacity" }
        require(reportQueueCapacity > 0) { "reportQueueCapacity must be positive, got $reportQueueCapacity" }
    }

    suspend fun run(): Map<String, Long> {
        val runners = config.analyzers.analyzers.map { analyzerConfig ->
            AnalyzerRunner(analyzerConfig, stdout)
        }
        val reports = config.reports.reports
        val hasReports = reports.isNotEmpty()

        var destinations: ReportDestinations? = null
        try {
            withContext(Dispatchers.IO) {
                if (hasReports) {
                    validateConfiguration(config.sources, config.analyzers, config.reports)
                    destinations = ReportDestinations(config.reports, stdout, stderr)
                }
            }
            val reportDestinations = destinations
            coroutineScope {
                for (runner in runners) {
                    currentCoroutineContext().ensureActive()
                    withContext(Dispatchers.IO) {
                        runner.runBegin()
                    }
                }

                val reportBus = if (hasReports) BoundedReportBus(reportQueueCapacity) else null
                val recordChannels = runners.map { Channel<LogRecord>(channelCapacity) }
                val snapshotChannels = runners.map { Channel<SnapshotRequest>(Channel.BUFFERED) }

                val afterEachByAnalyzer = buildAfterEachMap(reports, runners)

                val writerJob = if (reportBus != null && reportDestinations != null) {
                    launch(Dispatchers.IO) {
                        reportBus.drainTo { payload ->
                            reportDestinations.write(payload)
                        }
                    }
                } else {
                    null
                }

                val analyzerJobs = runners.indices.map { idx ->
                    val runner = runners[idx]
                    val recordCh = recordChannels[idx]
                    val snapshotCh = snapshotChannels[idx]
                    val afterEachReports = afterEachByAnalyzer[runner.name].orEmpty()

                    launch(Dispatchers.IO) {
                        try {
                            var snapshotsOpen = hasReports
                            while (true) {
                                val shouldContinue = select<Boolean> {
                                    if (snapshotsOpen) {
                                        snapshotCh.onReceiveCatching { res ->
                                            val req = res.getOrNull()
                                            if (req != null) {
                                                checkNotNull(reportBus).sendSnapshot(req.report, runner)
                                                req.completed.complete(Unit)
                                            } else {
                                                snapshotsOpen = false
                                            }
                                            true
                                        }
                                    }
                                    recordCh.onReceiveCatching { res ->
                                        val record = res.getOrNull()
                                        if (record != null) {
                                            reportBus?.awaitCapacity()
                                            runner.processRecord(record)
                                            val count = runner.processedRecords
                                            if (reportBus != null) {
                                                for (report in afterEachReports) {
                                                    val n = (report.trigger as ReportTrigger.AfterEach).recordCount
                                                    if (count % n == 0L) {
                                                        reportBus.sendSnapshot(report, runner)
                                                    }
                                                }
                                            }
                                            true
                                        } else {
                                            false
                                        }
                                    }
                                }
                                if (!shouldContinue) break
                            }
                        } catch (e: Throwable) {
                            recordCh.cancel(CancellationException("Analyzer '${runner.name}' stopped", e))
                            snapshotCh.cancel(CancellationException("Analyzer '${runner.name}' stopped", e))
                            throw e
                        }
                    }
                }

                val stopTimers = CompletableDeferred<Unit>()
                val runnerIndexByName = runners.withIndex().associate { it.value.name to it.index }
                val timerJobs = if (reportBus != null) {
                    reports.filter { it.trigger is ReportTrigger.Every }.map { report ->
                        val interval = (report.trigger as ReportTrigger.Every).interval
                        val targetIndices = when (val sel = report.analyzers) {
                            AnalyzerSelection.All -> runners.indices.toList()
                            is AnalyzerSelection.Names -> sel.names.map { runnerIndexByName.getValue(it) }
                        }
                        launch {
                            while (true) {
                                val tick = withTimeoutOrNull(interval) {
                                    stopTimers.await()
                                    false
                                } ?: true
                                if (!tick) break

                                reportBus.awaitCapacity()
                                if (stopTimers.isCompleted) break

                                for (targetIdx in targetIndices) {
                                    if (stopTimers.isCompleted) break
                                    val req = SnapshotRequest(report)
                                    snapshotChannels[targetIdx].send(req)
                                    req.completed.await()
                                }
                            }
                        }
                    }
                } else {
                    emptyList()
                }

                val sources = config.sources.sources.map(sourceFactory)
                val sourceJobs = sources.map { source ->
                    launch {
                        source.read { record ->
                            for (channel in recordChannels) {
                                channel.send(record)
                            }
                        }
                    }
                }

                sourceJobs.joinAll()
                stopTimers.complete(Unit)
                timerJobs.joinAll()

                for (ch in snapshotChannels) ch.close()
                for (ch in recordChannels) ch.close()
                analyzerJobs.joinAll()
                withContext(Dispatchers.IO) {
                    for (runner in runners) {
                        currentCoroutineContext().ensureActive()
                        runner.runEnd()
                    }
                }

                reportBus?.close()
                writerJob?.join()
            }
        } finally {
            if (destinations != null) {
                withContext(NonCancellable + Dispatchers.IO) {
                    runCatching { destinations?.close() }
                }
            }
        }

        return runners.associate { it.name to it.processedRecords }
    }

    private suspend fun BoundedReportBus.sendSnapshot(report: ReportConfig, runner: AnalyzerRunner) {
        send {
            val snapshot = runner.takeSnapshot(report.variables, report.counters)
            ReportPayload(report.destination, ReportFormatter.formatSnapshot(report.name, snapshot))
        }
    }

    private fun buildAfterEachMap(
        reports: List<ReportConfig>,
        runners: List<AnalyzerRunner>,
    ): Map<String, List<ReportConfig>> {
        val map = runners.associate { it.name to mutableListOf<ReportConfig>() }
        for (report in reports) {
            if (report.trigger is ReportTrigger.AfterEach) {
                val targets = when (val sel = report.analyzers) {
                    AnalyzerSelection.All -> runners.map { it.name }
                    is AnalyzerSelection.Names -> sel.names
                }
                for (name in targets) {
                    map[name]?.add(report)
                }
            }
        }
        return map
    }
}