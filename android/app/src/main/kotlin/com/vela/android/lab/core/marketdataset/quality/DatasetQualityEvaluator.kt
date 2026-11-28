package com.vela.android.lab.core.marketdataset.quality

import com.vela.android.lab.core.marketdataset.domain.*

/**
 * Quality policy V1. Pure: the same input and cutoff always give an equal report.
 * It never promotes a bar to FINAL, fills a missing minute, or grants training or trading permission.
 */
object DatasetQualityEvaluator {
    val POLICY_VERSION = QualityPolicyVersion(1)
    private const val MINUTE = 60L

    fun evaluate(input: SessionQualityInput, cutoff: MarketTimestamp): DatasetQualityReport {
        val visible = input.frames.filter { it.observedAt <= cutoff }
        val decided = visible.filter { it.disposition != ObservedDisposition.PENDING && it.decidedAt <= cutoff }
        val pending = (visible.size - decided.size).toLong()
        val signals = input.signals.filter { it.at <= cutoff }
        val truncated = input.firstUnrecordedAt?.let { it <= cutoff } == true
        val unconfirmed = decided.any { it.reason == QualityReason.PERSISTENCE_UNCONFIRMED }
        val receipts = decided.filter { it.disposition == ObservedDisposition.COMMITTED }
            .flatMap { it.receipts }.filter { it.availableAt <= cutoff }
        val ended = input.endedAt?.takeIf { it <= cutoff }

        val reasons = mutableListOf<QualityReason>()
        decided.forEach { frame -> frame.reason?.let(reasons::add) }
        visible.filter { it.clockRegression }.forEach { _ -> reasons += QualityReason.CLOCK_REGRESSION }
        receipts.filter { it.outOfOrder }.forEach { _ -> reasons += QualityReason.OUT_OF_ORDER_EVENT }
        signals.forEach { signal ->
            when (signal.kind) {
                ObservedSignalKind.CONNECTION_LOST -> reasons += QualityReason.CONNECTION_INTERRUPTED
                ObservedSignalKind.PROVIDER_ERROR -> reasons += QualityReason.PROVIDER_ERROR
                ObservedSignalKind.SESSION_INTERRUPTED -> reasons += QualityReason.SESSION_INTERRUPTED
                ObservedSignalKind.SESSION_FAILED -> reasons += QualityReason.SESSION_FAILED
                ObservedSignalKind.CONNECTION_RECOVERED -> Unit // Recovery never erases the interruption.
            }
        }
        if (truncated) reasons += QualityReason.SESSION_CAPACITY
        val issues = reasons.groupingBy { it }.eachCount().entries.sortedBy { it.key.ordinal }
            .map { QualityIssueCount(it.key, it.value.toLong()) }

        val symbols = input.symbols.sorted()
        val coverage = if (unconfirmed) emptyList() else symbols.map { symbol ->
            coverage(symbol, receipts, decided, signals, input.firstUnrecordedAt?.takeIf { truncated })
        }
        val status = when {
            cutoff < input.startedAt || unconfirmed -> DatasetQualityStatus.UNKNOWN
            issues.any { it.reason.degrades } -> DatasetQualityStatus.DEGRADED
            receipts.isEmpty() && pending == 0L -> DatasetQualityStatus.NO_DATA
            pending > 0 || ended == null || coverage.any { it.observedMinutes == 0L || it.missing.isNotEmpty() } ->
                DatasetQualityStatus.PARTIAL
            else -> DatasetQualityStatus.COMPLETE_WITHIN_OBSERVED_SCOPE
        }

        fun kind(kind: ObservedEvidenceKind) = receipts.count { it.kind == kind }.toLong()
        val persisted = if (unconfirmed) null else AcknowledgedEvidence(receipts.size.toLong(),
            kind(ObservedEvidenceKind.NEW_BAR), kind(ObservedEvidenceKind.BAR_CORRECTION),
            kind(ObservedEvidenceKind.DUPLICATE_BAR), kind(ObservedEvidenceKind.NON_BAR),
            receipts.maxOfOrNull { it.sequence })
        fun frames(disposition: ObservedDisposition) = decided.count { it.disposition == disposition }.toLong()
        fun rejected(predicate: (QualityReason) -> Boolean) =
            decided.count { frame -> frame.reason?.let(predicate) == true }.toLong()
        fun signalCount(kind: ObservedSignalKind) = signals.count { it.kind == kind }.toLong()
        val observed = if (truncated) null else ObservedInput(
            dataFrames = visible.size - frames(ObservedDisposition.CONTROL),
            committedFrames = frames(ObservedDisposition.COMMITTED),
            controlFrames = frames(ObservedDisposition.CONTROL),
            rejectedFrames = frames(ObservedDisposition.REJECTED),
            pendingFrames = pending,
            unsupportedProviderFieldFrames = rejected { it == QualityReason.UNSUPPORTED_PROVIDER_FIELDS },
            invalidTimestampFrames = rejected { it == QualityReason.INVALID_TIMESTAMP },
            clockRegressions = visible.count { it.clockRegression }.toLong(),
            outOfOrderEvents = receipts.count { it.outOfOrder }.toLong(),
            unresolvedRevisionFrames = rejected { it.category == QualityCategory.UNRESOLVED_REVISION },
            storageConflictFrames = rejected { it.category == QualityCategory.STORAGE_CONFLICT },
            overflowFrames = rejected { it.category == QualityCategory.OVERFLOW },
            connectionInterruptions = signalCount(ObservedSignalKind.CONNECTION_LOST),
            providerErrors = signalCount(ObservedSignalKind.PROVIDER_ERROR),
        )

        return DatasetQualityReport(POLICY_VERSION, input.sessionId, input.source, input.assetClass, frozenList(symbols),
            input.startedAt, input.activatedAt?.takeIf { it <= cutoff }, ended, cutoff, status, persisted, observed,
            frozenList(coverage), frozenList(issues),
            frozenList(limitations(input, receipts, open = ended == null, truncated = truncated)))
    }

    private fun coverage(symbol: String, receipts: List<ObservedReceipt>, decided: List<ObservedFrame>,
        signals: List<ObservedSignal>, unrecordedFrom: MarketTimestamp?): SymbolCoverage {
        // Earliest availability per observed minute: gap neighbours are compared in receipt time, not event time.
        val minutes = receipts.filter { it.symbol == symbol && it.kind != ObservedEvidenceKind.NON_BAR }
            .groupBy { it.eventTime }.mapValues { entry -> entry.value.minOf { it.availableAt } }
        val starts = minutes.keys.sorted()
        val missing = starts.zipWithNext().mapNotNull { (previous, next) ->
            val count = (next.epochSecond - previous.epochSecond) / MINUTE - 1
            if (count <= 0) return@mapNotNull null
            val first = previous.plusSeconds(MINUTE)
            val last = next.plusSeconds(-MINUTE)
            val from = minOf(minutes.getValue(previous), minutes.getValue(next))
            val to = maxOf(minutes.getValue(previous), minutes.getValue(next))
            MissingMinuteRange(first, last, count,
                frozenList(causes(symbol, first, last, from, to, decided, signals, unrecordedFrom)))
        }
        return SymbolCoverage(symbol, starts.size.toLong(), starts.firstOrNull(), starts.lastOrNull(), frozenList(missing))
    }

    private fun causes(symbol: String, first: MarketTimestamp, last: MarketTimestamp, from: MarketTimestamp,
        to: MarketTimestamp, decided: List<ObservedFrame>, signals: List<ObservedSignal>,
        unrecordedFrom: MarketTimestamp?): List<GapCause> {
        val causes = mutableSetOf<GapCause>()
        for (frame in decided) {
            if (frame.disposition != ObservedDisposition.REJECTED) continue
            if (frame.rejectedBars.any { it.symbol == symbol && it.startTime >= first && it.startTime <= last }) {
                causes += GapCause.REJECTED_INPUT_FOR_INTERVAL
            }
            if (frame.observedAt < from || frame.observedAt > to) continue
            if (frame.reason?.category == QualityCategory.OVERFLOW) causes += GapCause.OVERFLOW_NEARBY
            else if (frame.rejectedBars.isEmpty()) causes += GapCause.UNIDENTIFIED_REJECTION_NEARBY
        }
        if (unrecordedFrom != null && unrecordedFrom <= to) causes += GapCause.OVERFLOW_NEARBY
        var lostAt: MarketTimestamp? = null
        fun overlaps(start: MarketTimestamp, end: MarketTimestamp?) = start <= to && (end == null || end >= from)
        for (signal in signals) {
            if (signal.kind == ObservedSignalKind.CONNECTION_LOST && lostAt == null) lostAt = signal.at
            val start = lostAt
            if (signal.kind == ObservedSignalKind.CONNECTION_RECOVERED && start != null) {
                if (overlaps(start, signal.at)) causes += GapCause.CONNECTION_INTERRUPTION_NEARBY
                lostAt = null
            }
        }
        lostAt?.let { if (overlaps(it, null)) causes += GapCause.CONNECTION_INTERRUPTION_NEARBY }
        return if (causes.isEmpty()) listOf(GapCause.UNEXPLAINED) else causes.sortedBy { it.ordinal }
    }

    private fun limitations(input: SessionQualityInput, receipts: List<ObservedReceipt>, open: Boolean,
        truncated: Boolean): List<QualityLimitation> = buildList {
        add(QualityLimitation.OBSERVATIONS_NOT_DURABLE)
        add(QualityLimitation.PROVIDER_COMPLETENESS_NOT_PROVEN)
        add(QualityLimitation.MARKET_CALENDAR_UNAVAILABLE)
        add(QualityLimitation.EDGES_OUTSIDE_OBSERVED_BARS_NOT_ASSESSED)
        add(QualityLimitation.FINALITY_NOT_ESTABLISHED)
        add(QualityLimitation.NO_TRADING_OR_TRAINING_AUTHORIZATION)
        val candidate = input.symbols.isNotEmpty() && input.symbols.all { symbol ->
            DatasetSourcePolicy.isCandidate(MarketInstrumentIdentity(input.assetClass, input.source.provider, input.source.feed,
                CanonicalMarketSymbol(symbol), ProviderMarketSymbol(symbol)), input.source)
        }
        if (!candidate) add(QualityLimitation.NON_REAL_SOURCE_EXCLUDED_FROM_REAL_LEARNING)
        if (receipts.any { it.kind == ObservedEvidenceKind.NON_BAR }) add(QualityLimitation.NON_BAR_DUPLICATES_NOT_EVALUATED)
        if (open) add(QualityLimitation.SESSION_OPEN)
        if (truncated) add(QualityLimitation.OBSERVATION_LOG_TRUNCATED)
    }
}
