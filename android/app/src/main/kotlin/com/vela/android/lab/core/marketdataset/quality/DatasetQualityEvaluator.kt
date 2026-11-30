package com.vela.android.lab.core.marketdataset.quality

import com.vela.android.lab.core.marketdataset.domain.*

/**
 * Quality policy V5. Pure: the same input, cutoff and boundary always give an equal report.
 * It never promotes a bar to FINAL, fills a missing minute, or grants training or trading permission.
 *
 * V2 differs from V1: availability clock regressions are reported and degrade; truncated refusal detail is flagged
 * and weakens gap attribution; a cutoff before the session start yields unknown counts instead of zeros.
 *
 * V3 differs from V2: observations carry their causal order. A current report accounts for all of them. A historical
 * report also includes what was observed before something claiming a time at or before the cutoff and, when that
 * contradicts the claimed times, gives no counts. Contradictory claimed times are reported and degrade.
 *
 * V4 differs from V3: a delivery of unknown persistence is its own count, never a rejection; a refusal made because
 * reconciliation is pending, or a session ending while its writer is blocked, leaves the report UNKNOWN.
 *
 * V5 differs from V4: a session whose processing failed closed reads UNKNOWN with no counts and no coverage, and input
 * refused by a trusted time check is reported. Results of earlier versions are not reproduced by this version.
 */
object DatasetQualityEvaluator {
    val POLICY_VERSION = QualityPolicyVersion(5)
    private const val MINUTE = 60L

    /**
     * Historical report: the observations up to [boundary] as of [cutoff]. Equal arguments give an equal report;
     * a cutoff alone does not, because later observations may claim earlier times.
     */
    fun evaluate(input: SessionQualityInput, cutoff: MarketTimestamp, boundary: Long? = null): DatasetQualityReport =
        if (cutoff < input.startedAt) beforeStart(input, cutoff, boundary) else assess(input, cutoff, boundary)

    /** Current operational report: every observation up to [boundary], whatever time it claims. */
    fun evaluateCurrent(input: SessionQualityInput, boundary: Long? = null): DatasetQualityReport =
        assess(input, null, boundary)

    /** The requested boundary is not one of these observations. */
    fun unknownBoundary(input: SessionQualityInput, cutoff: MarketTimestamp?): DatasetQualityReport =
        nothing(input, cutoff, null, QualityLimitation.UNKNOWN_OBSERVATION_BOUNDARY)

    /** explained: this delivery already carries a clock regression of its own. */
    private class Claim(val position: Long, val at: MarketTimestamp, val explained: Boolean)

    private fun assess(input: SessionQualityInput, cutoff: MarketTimestamp?, boundary: Long?): DatasetQualityReport {
        fun within(sequence: Long?) = boundary == null || sequence == null || sequence <= boundary
        val offered = input.frames.filter { within(it.position) }
        val noted = input.signals.filter { within(it.knownAt) }
        val activation = input.activatedAt?.takeIf { within(input.activatedPosition) }
        val end = input.endedAt?.takeIf { within(input.endedKnownAt) }

        val claims = buildList {
            offered.forEach { frame ->
                val explained = frame.clockRegression || frame.availabilityRegression ||
                    (within(frame.decisionKnownAt) && frame.regressedWhenDecided)
                frame.position?.let { add(Claim(it, frame.claimedAt, explained)) }
            }
            noted.forEach { signal -> signal.position?.let { add(Claim(it, signal.at, false)) } }
            if (activation != null) input.activatedPosition?.let { add(Claim(it, activation, false)) }
            if (end != null) input.endedPosition?.let { add(Claim(it, end, false)) }
        }
        // The last position claiming a time at or before the cutoff. Everything observed up to it came earlier.
        val reached = cutoff?.let { limit -> claims.filter { it.at <= limit }.maxOfOrNull { it.position } }
        fun happened(position: Long?, at: MarketTimestamp) = cutoff == null || at <= cutoff ||
            (position != null && reached != null && position <= reached)
        // A delivery that was refused, or that reported a provider error, also belongs to a cutoff reaching only the
        // earlier time it declared. Accepted and still pending input belongs from the later one.
        val providerErrors = noted.filter { it.kind == ObservedSignalKind.PROVIDER_ERROR }.mapNotNullTo(HashSet()) { it.position }
        fun onlyEarlierTimeReached(frame: ObservedFrame): Boolean {
            val problem = within(frame.decisionKnownAt) && (frame.disposition == ObservedDisposition.REJECTED ||
                frame.disposition == ObservedDisposition.RECONCILIATION ||
                frame.disposition == ObservedDisposition.UNCONFIRMED || frame.position in providerErrors)
            return cutoff != null && problem && frame.earliestClaimedAt <= cutoff &&
                !happened(frame.position, frame.claimedAt)
        }
        val visible = offered.filter { happened(it.position, it.claimedAt) || onlyEarlierTimeReached(it) }
        // Something that belongs to the cutoff claims a later time: the claims cannot say what the cutoff saw.
        val contradicted = cutoff != null && (claims.any { it.at > cutoff && happened(it.position, it.at) } ||
            visible.any { it.claimedAt > cutoff })
        fun isDecided(frame: ObservedFrame) = frame.disposition != ObservedDisposition.PENDING &&
            within(frame.decisionKnownAt) && (happened(frame.decisionPosition, frame.decidedAt) ||
                (onlyEarlierTimeReached(frame) && frame.decisionPosition == frame.position))
        val decided = visible.filter(::isDecided)
        val pending = (visible.size - decided.size).toLong()
        // A signal a delivery caused is included whenever that delivery is.
        val deliveries = visible.mapNotNullTo(HashSet()) { it.position }
        val signals = noted.filter { happened(it.position, it.at) || it.position in deliveries }
        val truncated = input.firstUnrecordedAt?.let { happened(input.firstUnrecordedPosition, it) } == true
        val detailTruncated = decided.any { it.rejectedBarsTruncated }
        val aborted = input.processingAborted
        val unconfirmed = aborted || decided.any { it.reason in UNCONFIRMED } ||
            signals.any { it.kind == ObservedSignalKind.RECONCILIATION_PENDING }
        val receipts = decided.filter { it.disposition == ObservedDisposition.COMMITTED }
            .flatMap { it.receipts }.filter { cutoff == null || it.availableAt <= cutoff }
        val ended = end?.takeIf { happened(input.endedPosition, it) }

        // One availability regression per frame, whether it is still queued, was refused for it or for something else.
        val regressed = visible.count { frame ->
            frame.availabilityRegression || (isDecided(frame) &&
                (frame.regressedWhenDecided || frame.reason == QualityReason.AVAILABILITY_CLOCK_REGRESSION))
        }
        val backwards = unexplainedBackwardSteps(claims.filter { happened(it.position, it.at) })
        val reasons = mutableListOf<QualityReason>()
        decided.forEach { frame ->
            frame.reason?.takeIf { it != QualityReason.AVAILABILITY_CLOCK_REGRESSION }?.let(reasons::add)
        }
        repeat(regressed) { reasons += QualityReason.AVAILABILITY_CLOCK_REGRESSION }
        visible.filter { it.clockRegression }.forEach { _ -> reasons += QualityReason.CLOCK_REGRESSION }
        receipts.filter { it.outOfOrder }.forEach { _ -> reasons += QualityReason.OUT_OF_ORDER_EVENT }
        signals.forEach { signal ->
            when (signal.kind) {
                ObservedSignalKind.CONNECTION_LOST -> reasons += QualityReason.CONNECTION_INTERRUPTED
                ObservedSignalKind.PROVIDER_ERROR -> reasons += QualityReason.PROVIDER_ERROR
                ObservedSignalKind.SESSION_INTERRUPTED -> reasons += QualityReason.SESSION_INTERRUPTED
                ObservedSignalKind.SESSION_FAILED -> reasons += QualityReason.SESSION_FAILED
                ObservedSignalKind.RECONCILIATION_PENDING -> reasons += QualityReason.RECONCILIATION_PENDING
                ObservedSignalKind.CONNECTION_RECOVERED -> Unit // Recovery never erases the interruption.
            }
        }
        if (truncated) reasons += QualityReason.SESSION_CAPACITY
        if (aborted) reasons += QualityReason.PROCESSING_ABORTED
        repeat(if (contradicted) maxOf(backwards, 1) else backwards) {
            reasons += QualityReason.OBSERVATION_ORDER_INCONSISTENT
        }
        val issues = reasons.groupingBy { it }.eachCount().entries.sortedBy { it.key.ordinal }
            .map { QualityIssueCount(it.key, it.value.toLong()) }

        val symbols = input.symbols.sorted()
        val coverage = if (unconfirmed || contradicted) emptyList() else symbols.map { symbol ->
            coverage(symbol, receipts, decided, signals, input.firstUnrecordedAt?.takeIf { truncated }, detailTruncated)
        }
        val status = when {
            unconfirmed -> DatasetQualityStatus.UNKNOWN
            issues.any { it.reason.degrades } -> DatasetQualityStatus.DEGRADED
            receipts.isEmpty() && pending == 0L -> DatasetQualityStatus.NO_DATA
            pending > 0 || ended == null || coverage.any { it.observedMinutes == 0L || it.missing.isNotEmpty() } ->
                DatasetQualityStatus.PARTIAL
            else -> DatasetQualityStatus.COMPLETE_WITHIN_OBSERVED_SCOPE
        }

        fun kind(kind: ObservedEvidenceKind) = receipts.count { it.kind == kind }.toLong()
        val persisted = if (unconfirmed || contradicted) null else AcknowledgedEvidence(receipts.size.toLong(),
            kind(ObservedEvidenceKind.NEW_BAR), kind(ObservedEvidenceKind.BAR_CORRECTION),
            kind(ObservedEvidenceKind.DUPLICATE_BAR), kind(ObservedEvidenceKind.NON_BAR),
            receipts.maxOfOrNull { it.sequence })
        fun frames(disposition: ObservedDisposition) = decided.count { it.disposition == disposition }.toLong()
        fun rejected(predicate: (QualityReason) -> Boolean) = decided.count { frame ->
            frame.disposition == ObservedDisposition.REJECTED && frame.reason?.let(predicate) == true
        }.toLong()
        fun signalCount(kind: ObservedSignalKind) = signals.count { it.kind == kind }.toLong()
        val observed = if (truncated || contradicted || aborted) null else ObservedInput(
            dataFrames = visible.size - frames(ObservedDisposition.CONTROL),
            committedFrames = frames(ObservedDisposition.COMMITTED),
            controlFrames = frames(ObservedDisposition.CONTROL),
            rejectedFrames = frames(ObservedDisposition.REJECTED),
            pendingFrames = pending,
            unsupportedProviderFieldFrames = rejected { it == QualityReason.UNSUPPORTED_PROVIDER_FIELDS },
            invalidTimestampFrames = rejected { it == QualityReason.INVALID_TIMESTAMP },
            clockRegressions = visible.count { it.clockRegression }.toLong(),
            availabilityRegressions = regressed.toLong(),
            outOfOrderEvents = receipts.count { it.outOfOrder }.toLong(),
            unresolvedRevisionFrames = rejected { it.category == QualityCategory.UNRESOLVED_REVISION },
            storageConflictFrames = rejected { it.category == QualityCategory.STORAGE_CONFLICT },
            overflowFrames = rejected { it.category == QualityCategory.OVERFLOW },
            connectionInterruptions = signalCount(ObservedSignalKind.CONNECTION_LOST),
            providerErrors = signalCount(ObservedSignalKind.PROVIDER_ERROR),
            unconfirmedFrames = frames(ObservedDisposition.UNCONFIRMED),
        )

        val limitations = limitations(input, receipts, open = ended == null, truncated = truncated, detail = detailTruncated) +
            (if (contradicted) listOf(QualityLimitation.HISTORICAL_ACCOUNTING_UNAVAILABLE) else emptyList()) +
            (if (aborted) listOf(QualityLimitation.PROCESSING_ABORTED) else emptyList())
        return DatasetQualityReport(POLICY_VERSION, input.sessionId, input.source, input.assetClass, frozenList(symbols),
            input.startedAt, activation?.takeIf { happened(input.activatedPosition, it) }, ended, cutoff, status, persisted,
            observed, frozenList(coverage), frozenList(issues), frozenList(limitations), detailTruncated, boundary)
    }

    /** Steps back in claimed time, in causal order, that no clock regression already accounts for. */
    private fun unexplainedBackwardSteps(claims: List<Claim>): Int {
        // A delivery and the signals it caused share one position and one claimed time.
        val steps = claims.groupBy { it.position }.entries.sortedBy { it.key }
            .map { (_, same) -> same.first().at to same.any { it.explained } }
        return steps.zipWithNext().count { (earlier, later) -> later.first < earlier.first && !later.second }
    }

    /** Nothing is inferred about a session that did not exist yet: no counts, no empty observation, no coverage. */
    private fun beforeStart(input: SessionQualityInput, cutoff: MarketTimestamp, boundary: Long?): DatasetQualityReport =
        nothing(input, cutoff, boundary, QualityLimitation.SESSION_NOT_STARTED)

    private fun nothing(input: SessionQualityInput, cutoff: MarketTimestamp?, boundary: Long?,
        why: QualityLimitation): DatasetQualityReport {
        val symbols = input.symbols.sorted()
        val limitations = limitations(input, emptyList(), open = false, truncated = false, detail = false) + why
        return DatasetQualityReport(POLICY_VERSION, input.sessionId, input.source, input.assetClass, frozenList(symbols),
            input.startedAt, null, null, cutoff, DatasetQualityStatus.UNKNOWN, null, null, emptyList(), emptyList(),
            frozenList(limitations), false, boundary)
    }

    private fun coverage(symbol: String, receipts: List<ObservedReceipt>, decided: List<ObservedFrame>,
        signals: List<ObservedSignal>, unrecordedFrom: MarketTimestamp?, detailTruncated: Boolean): SymbolCoverage {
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
                frozenList(causes(symbol, first, last, from, to, decided, signals, unrecordedFrom, detailTruncated)))
        }
        return SymbolCoverage(symbol, starts.size.toLong(), starts.firstOrNull(), starts.lastOrNull(), frozenList(missing))
    }

    private fun causes(symbol: String, first: MarketTimestamp, last: MarketTimestamp, from: MarketTimestamp,
        to: MarketTimestamp, decided: List<ObservedFrame>, signals: List<ObservedSignal>,
        unrecordedFrom: MarketTimestamp?, detailTruncated: Boolean): List<GapCause> {
        val causes = mutableSetOf<GapCause>()
        for (frame in decided) {
            if (frame.disposition != ObservedDisposition.REJECTED) continue
            if (frame.rejectedBars.any { it.symbol == symbol && it.startTime >= first && it.startTime <= last }) {
                causes += GapCause.REJECTED_INPUT_FOR_INTERVAL
            }
            if (frame.claimedAt < from || frame.claimedAt > to) continue
            if (frame.reason?.category == QualityCategory.OVERFLOW) causes += GapCause.OVERFLOW_NEARBY
            // A frame whose minutes were dropped was readable: it is truncation, not an unidentified refusal.
            else if (frame.rejectedBars.isEmpty() && !frame.rejectedBarsTruncated) causes += GapCause.UNIDENTIFIED_REJECTION_NEARBY
        }
        // Dropped minutes can be any minute, so no range may be called unexplained.
        if (detailTruncated) causes += GapCause.REJECTION_DETAIL_TRUNCATED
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
        truncated: Boolean, detail: Boolean): List<QualityLimitation> = buildList {
        add(QualityLimitation.OBSERVATIONS_NOT_DURABLE)
        add(QualityLimitation.PROVIDER_COMPLETENESS_NOT_PROVEN)
        add(QualityLimitation.MARKET_CALENDAR_UNAVAILABLE)
        add(QualityLimitation.EDGES_OUTSIDE_OBSERVED_BARS_NOT_ASSESSED)
        add(QualityLimitation.FINALITY_NOT_ESTABLISHED)
        add(QualityLimitation.NO_TRADING_OR_TRAINING_AUTHORIZATION)
        add(QualityLimitation.TIME_CLAIMS_NOT_VERIFIED)
        val candidate = input.symbols.isNotEmpty() && input.symbols.all { symbol ->
            DatasetSourcePolicy.isCandidate(MarketInstrumentIdentity(input.assetClass, input.source.provider, input.source.feed,
                CanonicalMarketSymbol(symbol), ProviderMarketSymbol(symbol)), input.source)
        }
        if (!candidate) add(QualityLimitation.NON_REAL_SOURCE_EXCLUDED_FROM_REAL_LEARNING)
        if (receipts.any { it.kind == ObservedEvidenceKind.NON_BAR }) add(QualityLimitation.NON_BAR_DUPLICATES_NOT_EVALUATED)
        if (open) add(QualityLimitation.SESSION_OPEN)
        if (truncated) add(QualityLimitation.OBSERVATION_LOG_TRUNCATED)
        if (detail) add(QualityLimitation.REJECTED_BAR_DETAIL_TRUNCATED)
    }

    private val UNCONFIRMED = setOf(QualityReason.PERSISTENCE_UNCONFIRMED, QualityReason.PERSISTENCE_RECONCILIATION_REQUIRED,
        QualityReason.RECONCILIATION_PENDING)
}
