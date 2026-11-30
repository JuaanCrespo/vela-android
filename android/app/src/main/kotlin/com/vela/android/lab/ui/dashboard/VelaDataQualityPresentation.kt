package com.vela.android.lab.ui.dashboard

import com.vela.android.lab.core.marketdataset.quality.DatasetQualityReport
import com.vela.android.lab.core.marketdataset.quality.DatasetQualityStatus
import com.vela.android.lab.core.marketdataset.quality.QualityCategory
import com.vela.android.lab.core.marketdataset.quality.QualityLimitation
import com.vela.android.lab.core.marketdataset.quality.QualityReason

internal data class DataQualityUiState(val status: String, val explanation: String, val received: String,
    val rejected: String, val missing: String, val nextStep: String)

internal data class DataQualityPanel(val status: String, val explanation: String, val toggleLabel: String,
    val toggleState: String, val details: List<String>)

/** Pure mapping of an actual quality report. Without one it says so; it never reads, collects or opens anything. */
internal object VelaDataQualityPresentation {
    private val text = VelaStatusOverviewContent.Quality
    /** What is stored could not be confirmed, or a write waits for that confirmation. */
    private val persistence = setOf(QualityReason.PERSISTENCE_UNCONFIRMED, QualityReason.PERSISTENCE_RECONCILIATION_REQUIRED,
        QualityReason.RECONCILIATION_PENDING, QualityReason.PROCESSING_ABORTED)

    fun from(report: DatasetQualityReport?): DataQualityUiState {
        if (report == null) {
            return DataQualityUiState(text.notEvaluated, text.noReport, line(text.receivedLabel, null),
                line(text.rejectedLabel, null), line(text.missingLabel, null), text.nextNoReport)
        }
        val (status, explanation, next) = when (report.status) {
            DatasetQualityStatus.UNKNOWN -> when {
                report.cutoff?.let { it < report.startedAt } == true ->
                    Triple(text.notEvaluated, text.beforeStart, text.nextNoReport)
                QualityLimitation.UNKNOWN_OBSERVATION_BOUNDARY in report.limitations ->
                    Triple(text.notEvaluated, text.noReport, text.nextNoReport)
                report.issues.any { it.reason in persistence } -> Triple(text.unconfirmed, text.review, text.nextUnconfirmed)
                else -> Triple(text.notEvaluated, text.noReport, text.nextNoReport)
            }
            DatasetQualityStatus.NO_DATA -> Triple(text.noData, text.empty, text.nextEmpty)
            DatasetQualityStatus.PARTIAL -> Triple(text.incomplete, incompleteReason(report), text.nextIncomplete)
            DatasetQualityStatus.DEGRADED -> Triple(text.problems, problemReason(report), text.nextProblems)
            DatasetQualityStatus.COMPLETE_WITHIN_OBSERVED_SCOPE -> Triple(text.evaluated, text.complete, text.nextEvaluated)
        }
        val observed = report.observed
        // When storage could not be confirmed, a refused count would claim to know what was not stored.
        val rejected = if (report.persisted == null) null else observed?.rejectedFrames
        return DataQualityUiState(status, explanation,
            line(text.receivedLabel, observed?.dataFrames?.let(::deliveries)),
            line(text.rejectedLabel, rejected?.let(::deliveries)),
            line(text.missingLabel, missing(report)), next)
    }

    fun panel(state: DataQualityUiState, expanded: Boolean): DataQualityPanel = DataQualityPanel(state.status,
        state.explanation, if (expanded) text.hideDetails else text.showDetails,
        if (expanded) text.detailsShown else text.detailsHidden,
        if (expanded) listOf(state.received, state.rejected, state.missing, state.nextStep) else emptyList())

    private fun line(label: String, value: String?) = "$label: ${value ?: text.unavailable}"

    private fun deliveries(count: Long) = if (count == 1L) "1 envío" else "$count envíos"

    private fun incompleteReason(report: DatasetQualityReport): String = when {
        (report.observed?.pendingFrames ?: 0L) > 0L -> text.pending
        report.endedAt == null -> text.open
        report.coverage.any { it.observedMinutes > 0L } -> text.missingData
        else -> text.noMinuteData
    }

    private fun problemReason(report: DatasetQualityReport): String {
        if (QualityLimitation.HISTORICAL_ACCOUNTING_UNAVAILABLE in report.limitations) return text.timesInconsistent
        val categories = report.issues.filter { it.reason.degrades }.map { it.reason.category }.toSet()
        val refusal = setOf(QualityCategory.REJECTED_INPUT, QualityCategory.UNRESOLVED_REVISION, QualityCategory.STORAGE_CONFLICT)
        val main = when {
            QualityCategory.LIFECYCLE in categories -> text.failed
            QualityCategory.CONNECTION in categories -> text.connection
            QualityCategory.OVERFLOW in categories -> text.overflow
            categories.any { it in refusal } -> text.refused
            else -> text.clock
        }
        val refused = (report.observed?.rejectedFrames ?: 0L) > 0L
        return if (refused && main != text.refused) "$main ${text.alsoRefused}" else main
    }

    private fun missing(report: DatasetQualityReport): String? {
        if (report.observed == null || report.coverage.none { it.observedMinutes > 0L }) return null
        val ranges = report.coverage.flatMap { it.missing }
        val minutes = ranges.sumOf { it.minutes }
        val withoutData = report.coverage.count { it.observedMinutes == 0L }
        val gaps = if (ranges.isEmpty()) text.noGaps else
            "${ranges.size} (${if (minutes == 1L) "1 minuto" else "$minutes minutos"} en total)"
        return when (withoutData) {
            0 -> gaps
            1 -> "$gaps; 1 activo sin datos"
            else -> "$gaps; $withoutData activos sin datos"
        }
    }
}
