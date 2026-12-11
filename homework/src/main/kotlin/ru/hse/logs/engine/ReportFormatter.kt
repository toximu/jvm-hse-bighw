package ru.hse.logs.engine

import kotlin.collections.iterator

internal object ReportFormatter {
    fun formatSnapshot(reportName: String, snapshot: AnalyzerSnapshot): List<String> {
        val lines = ArrayList<String>(1 + snapshot.variables.size + snapshot.counters.size)
        lines += "$reportName\t${snapshot.analyzerName}\trecords\t${snapshot.processedRecords}"

        for ((varName, value) in snapshot.variables) {
            lines += "$reportName\t${snapshot.analyzerName}\tvar\t$varName\t$value"
        }

        for ((counterName, entries) in snapshot.counters) {
            if (entries.isEmpty()) {
                lines += "$reportName\t${snapshot.analyzerName}\tcounter\t$counterName\t(empty)"
            } else {
                for ((key, count) in entries) {
                    lines += "$reportName\t${snapshot.analyzerName}\tcounter\t$counterName\t$key\t$count"
                }
            }
        }
        return lines
    }
}