package com.vela.android.lab.core.marketdataset.collector

import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.ingestion.*
import com.vela.android.lab.core.marketdataset.quality.*

/**
 * One bounded offline session. Synchronous: no thread, timer, retry, socket or clock. The caller supplies
 * every time. A frame is processed atomically; durable sequences advance only after a committed frame, so a
 * rejected or control frame leaves no hole and its tentative positions are used by the next accepted frame.
 */
class OfflineCollectorSession internal constructor(
    val request: CollectorSessionRequest,
    private val writer: ValidatedEvidenceWriter,
    private val limits: CollectorLimits,
    val startedAt: MarketTimestamp,
) {
    private class Queued(val ordinal: Long, val input: CollectorInput, val observedAt: MarketTimestamp, val clockRegression: Boolean)

    private var current = checkNotNull(CollectorStateMachine.next(CollectorState.IDLE, CollectorEvent.START))
    private val queue = ArrayDeque<Queued>()
    private var queuedChars = 0
    private val frames = mutableListOf<ObservedFrame>()
    private val signals = mutableListOf<ObservedSignal>()
    private val diagnostics = mutableListOf<CollectorDiagnostic>()
    private val latestEventTimes = HashMap<Pair<String, RawMarketEventType>, MarketTimestamp>()
    private var latestReceivedAt: MarketTimestamp? = null
    private var activatedAt: MarketTimestamp? = null
    private var endedAt: MarketTimestamp? = null
    private var failure: QualityReason? = null
    private var firstUnrecordedAt: MarketTimestamp? = null
    private var inFlight = 0
    private var nextSequence = 0L
    private var retainedRejectedBars = 0
    private var offered = 0L
    private var committedFrames = 0L
    private var controlFrames = 0L
    private var rejectedFrames = 0L
    private var overflowFrames = 0L
    private var discardedFrames = 0L
    private var outsideFrames = 0L
    private var interruptions = 0L
    private var connectionDown = false
    private var providerErrors = 0L
    private var unrecorded = 0L

    val state: CollectorState get() = synchronized(this) { current }

    @Synchronized fun activate(at: MarketTimestamp): CollectorTransition =
        transition(CollectorEvent.ACTIVATE) { activatedAt = at }

    @Synchronized fun connectionLost(at: MarketTimestamp): CollectorTransition =
        transition(CollectorEvent.CONNECTION_LOST) {
            interruptions++
            connectionDown = true
            signal(at, ObservedSignalKind.CONNECTION_LOST)
        }

    /** Returns to COLLECTING after any degradation. Counters, diagnostics and quality problems remain. */
    @Synchronized fun recover(at: MarketTimestamp): CollectorTransition =
        transition(CollectorEvent.RECOVER) {
            if (connectionDown) signal(at, ObservedSignalKind.CONNECTION_RECOVERED)
            connectionDown = false
        }

    @Synchronized fun offer(input: CollectorInput): CollectorOffer {
        val ordinal = offered++
        val observedAt = maxOf(input.receivedAt, input.availableAt)
        val regression = latestReceivedAt?.let { input.receivedAt < it } == true
        if (!regression) latestReceivedAt = input.receivedAt
        fun refuse(status: CollectorOfferStatus, reason: QualityReason): CollectorOffer {
            val frame = ObservedFrame(observedAt, ObservedDisposition.REJECTED, reason, clockRegression = regression)
            if (hasRoom()) record(ordinal, frame) else unrecorded(observedAt)
            return CollectorOffer(ordinal, status)
        }
        if (current != CollectorState.COLLECTING && current != CollectorState.DEGRADED) {
            outsideFrames++
            return refuse(CollectorOfferStatus.NOT_COLLECTING,
                if (current == CollectorState.STARTING) QualityReason.INPUT_BEFORE_ACTIVATION else QualityReason.INPUT_AFTER_STOP)
        }
        val status = when {
            !hasRoom() -> CollectorOfferStatus.SESSION_CAPACITY to QualityReason.SESSION_CAPACITY
            input.text.length > MAX_FRAME_CHARS -> CollectorOfferStatus.FRAME_TOO_LARGE to QualityReason.FRAME_TOO_LARGE
            queue.size >= limits.maxQueuedFrames || queuedChars + input.text.length > limits.maxQueuedChars ->
                CollectorOfferStatus.OVERFLOW to QualityReason.QUEUE_OVERFLOW
            else -> null
        }
        if (status != null) {
            overflowFrames++
            apply(CollectorEvent.DATA_PROBLEM)
            return refuse(status.first, status.second)
        }
        queue.addLast(Queued(ordinal, input, observedAt, regression))
        queuedChars += input.text.length
        return CollectorOffer(ordinal, CollectorOfferStatus.QUEUED)
    }

    /** null when there is nothing to process or the session no longer processes input. */
    @Synchronized fun processNext(): CollectorFrameResult? {
        if (current != CollectorState.COLLECTING && current != CollectorState.DEGRADED && current != CollectorState.STOPPING) return null
        val item = queue.removeFirstOrNull() ?: return null
        queuedChars -= item.input.text.length
        inFlight = 1
        return try { process(item) } finally { inFlight = 0 }
    }

    /** Processes at most the frames queued when called. Stops early if the session fails. */
    @Synchronized fun drain(): List<CollectorFrameResult> {
        val results = mutableListOf<CollectorFrameResult>()
        for (index in 0 until queue.size) results += processNext() ?: break
        return results
    }

    @Synchronized fun requestStop(at: MarketTimestamp): CollectorTransition = transition(CollectorEvent.REQUEST_STOP) { }

    @Synchronized fun completeStop(at: MarketTimestamp): CollectorTransition {
        if (current == CollectorState.STOPPING && queue.isNotEmpty()) return CollectorTransition.REJECTED_PENDING_INPUT
        return transition(CollectorEvent.COMPLETE_STOP) { endedAt = at }
    }

    /** Graceful stop: no new input, queued input is processed, then STOPPED unless processing failed. */
    @Synchronized fun stop(at: MarketTimestamp): CollectorStop {
        val requested = requestStop(at)
        if (requested != CollectorTransition.APPLIED) return CollectorStop(requested, emptyList())
        val results = drain()
        return CollectorStop(completeStop(at), results)
    }

    @Synchronized fun fail(at: MarketTimestamp): CollectorTransition =
        terminate(at, QualityReason.SESSION_FAILED, ObservedSignalKind.SESSION_FAILED)

    /** Abrupt end without draining: every queued input is recorded as discarded. */
    @Synchronized fun interrupt(at: MarketTimestamp): CollectorTransition =
        terminate(at, QualityReason.SESSION_INTERRUPTED, ObservedSignalKind.SESSION_INTERRUPTED)

    @Synchronized fun snapshot(): CollectorSessionSnapshot = CollectorSessionSnapshot(request.sessionId, current, startedAt,
        activatedAt, endedAt, failure, nextSequence, queue.size,
        CollectorCounters(offered, committedFrames, controlFrames, rejectedFrames, overflowFrames, discardedFrames,
            outsideFrames, nextSequence, interruptions, providerErrors, unrecorded), diagnostics.toList(), signals.toList())

    /** Computed from memory only; it opens and reads nothing. */
    @Synchronized fun qualityReport(cutoff: MarketTimestamp): DatasetQualityReport = DatasetQualityEvaluator.evaluate(
        SessionQualityInput(request.sessionId, request.source, request.assetClass, request.symbols, startedAt, activatedAt,
            endedAt, frames + queue.map {
                ObservedFrame(it.observedAt, ObservedDisposition.PENDING, clockRegression = it.clockRegression)
            }, signals.toList(), firstUnrecordedAt), cutoff)

    private fun transition(event: CollectorEvent, onApplied: () -> Unit): CollectorTransition {
        if (!apply(event)) return CollectorTransition.REJECTED_INVALID_STATE
        onApplied()
        return CollectorTransition.APPLIED
    }

    private fun apply(event: CollectorEvent): Boolean {
        current = CollectorStateMachine.next(current, event) ?: return false
        return true
    }

    private fun terminate(at: MarketTimestamp, reason: QualityReason, kind: ObservedSignalKind): CollectorTransition =
        transition(CollectorEvent.FAIL) {
            failure = reason
            endedAt = at
            while (true) {
                val item = queue.removeFirstOrNull() ?: break
                discardedFrames++
                record(item.ordinal, ObservedFrame(item.observedAt, ObservedDisposition.REJECTED,
                    QualityReason.DISCARDED_AT_TERMINATION, clockRegression = item.clockRegression,
                    decidedAt = maxOf(item.observedAt, at)))
            }
            queuedChars = 0
            signals += ObservedSignal(at, kind) // At most one per session: the termination is always observable.
        }

    /** Queued and in-flight input already own a place in the bounded log, so their outcome is always recorded. */
    private fun hasRoom(): Boolean = frames.size + signals.size + queue.size + inFlight < limits.maxRecordedEvents

    private fun unrecorded(at: MarketTimestamp) {
        unrecorded++
        firstUnrecordedAt = minOf(firstUnrecordedAt ?: at, at)
    }

    private fun signal(at: MarketTimestamp, kind: ObservedSignalKind) {
        if (hasRoom()) signals += ObservedSignal(at, kind) else unrecorded(at)
    }

    /** Callers either checked hasRoom() or record input that already owned a place. */
    private fun record(ordinal: Long, frame: ObservedFrame) {
        frames += frame
        if (frame.clockRegression) diagnostics += CollectorDiagnostic(ordinal, frame.observedAt, QualityReason.CLOCK_REGRESSION)
        frame.reason?.let { diagnostics += CollectorDiagnostic(ordinal, frame.observedAt, it) }
    }

    private fun process(item: Queued): CollectorFrameResult {
        val input = item.input
        val inspection = try { writer.inspect(input.text, input.receivedAt, input.availableAt) }
        catch (_: RuntimeException) { return rejected(item, QualityReason.UNREADABLE_FRAME, emptyList(), endsSession = true) }
        inspection.unreadable?.let {
            return rejected(item, if (it == DatasetIngestionReason.LIMIT_EXCEEDED) QualityReason.FRAME_TOO_LARGE
                else QualityReason.UNREADABLE_FRAME, emptyList())
        }
        val controls = inspection.elements.filterIsInstance<InspectedElement.Control>()
        val invalid = inspection.elements.filterIsInstance<InspectedElement.Invalid>()
        val market = inspection.elements.filterIsInstance<InspectedElement.Market>()
        val providerError = controls.any { it.kind == DatasetControlKind.PROVIDER_ERROR }
        if (providerError) { providerErrors++; signal(item.observedAt, ObservedSignalKind.PROVIDER_ERROR) }
        val bars = market.filter { it.type == RawMarketEventType.BAR || it.type == RawMarketEventType.BAR_UPDATE }
            .filter { it.symbol in request.symbols }.map { ObservedBarSlot(it.symbol, it.eventTime) }
        if (invalid.isNotEmpty()) return rejected(item, invalidReason(invalid.map { it.reason }), bars)
        if (market.isEmpty()) {
            controlFrames++
            record(item.ordinal, ObservedFrame(item.observedAt, ObservedDisposition.CONTROL, clockRegression = item.clockRegression))
            if (providerError) apply(CollectorEvent.DATA_PROBLEM)
            return CollectorFrameResult(item.ordinal, CollectorFrameDisposition.CONTROL, null, 0, null)
        }
        if (controls.isNotEmpty()) return rejected(item, QualityReason.MIXED_CONTROL_AND_MARKET, bars)
        if (market.any { it.symbol !in request.symbols }) return rejected(item, QualityReason.SYMBOL_OUT_OF_SCOPE, bars)
        if (nextSequence + market.size > limits.maxAcceptedReceipts) return rejected(item, QualityReason.SESSION_CAPACITY, bars)

        val outcome = try {
            writer.write(request.sessionId, IngestSequence(nextSequence), item.ordinal.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                input.text, input.receivedAt, input.availableAt)
        } catch (_: RuntimeException) { EvidenceWriteResult.Rejected(EvidenceRejection.PERSISTENCE_UNCONFIRMED) }
        return when (outcome) {
            is EvidenceWriteResult.Rejected -> rejected(item, qualityReason(outcome.rejection), bars, outcome.rejection.endsSession)
            is EvidenceWriteResult.Committed -> committed(item, outcome, market.size)
        }
    }

    private fun committed(item: Queued, outcome: EvidenceWriteResult.Committed, expected: Int): CollectorFrameResult {
        val first = nextSequence
        val contiguous = outcome.receipts.size == expected && outcome.receipts.withIndex().all { (index, receipt) ->
            receipt.position == IngestPosition(request.sessionId, IngestSequence(first + index))
        }
        // An acknowledgement that does not match the request cannot advance the durable sequence.
        if (!contiguous) return rejected(item, QualityReason.PERSISTENCE_UNCONFIRMED, emptyList(), endsSession = true)
        val receipts = outcome.receipts.map { receipt ->
            val series = receipt.symbol to
                (if (receipt.kind == AcknowledgedKind.NON_BAR) receipt.type else RawMarketEventType.BAR)
            val latest = latestEventTimes[series]
            val original = receipt.kind == AcknowledgedKind.NEW_BAR || receipt.kind == AcknowledgedKind.NON_BAR
            val outOfOrder = original && latest != null && receipt.eventTime < latest
            if (latest == null || receipt.eventTime > latest) latestEventTimes[series] = receipt.eventTime
            ObservedReceipt(receipt.position.sequence.value, receipt.symbol, observedKind(receipt.kind), receipt.eventTime,
                receipt.availableAt, outOfOrder)
        }
        nextSequence += expected
        committedFrames++
        record(item.ordinal, ObservedFrame(item.observedAt, ObservedDisposition.COMMITTED, receipts = receipts,
            clockRegression = item.clockRegression))
        return CollectorFrameResult(item.ordinal, CollectorFrameDisposition.COMMITTED, null, expected, first)
    }

    private fun rejected(item: Queued, reason: QualityReason, bars: List<ObservedBarSlot>,
        endsSession: Boolean = false): CollectorFrameResult {
        rejectedFrames++
        val retained = bars.distinct().take(limits.maxAcceptedReceipts - retainedRejectedBars)
        retainedRejectedBars += retained.size
        record(item.ordinal, ObservedFrame(item.observedAt, ObservedDisposition.REJECTED, reason, rejectedBars = retained,
            clockRegression = item.clockRegression))
        if (endsSession) {
            terminate(item.observedAt, reason, ObservedSignalKind.SESSION_FAILED)
        } else apply(CollectorEvent.DATA_PROBLEM)
        return CollectorFrameResult(item.ordinal, CollectorFrameDisposition.REJECTED, reason, 0, null)
    }

    private fun invalidReason(reasons: List<DatasetIngestionReason>): QualityReason = when {
        DatasetIngestionReason.MATERIAL_FIELDS_UNSUPPORTED_V1 in reasons -> QualityReason.UNSUPPORTED_PROVIDER_FIELDS
        reasons.any { it == DatasetIngestionReason.INVALID_TIMESTAMP || it == DatasetIngestionReason.INVALID_AVAILABILITY } ->
            QualityReason.INVALID_TIMESTAMP
        else -> QualityReason.INVALID_FIELD
    }

    private fun observedKind(kind: AcknowledgedKind) = when (kind) {
        AcknowledgedKind.NEW_BAR -> ObservedEvidenceKind.NEW_BAR
        AcknowledgedKind.BAR_CORRECTION -> ObservedEvidenceKind.BAR_CORRECTION
        AcknowledgedKind.DUPLICATE_BAR -> ObservedEvidenceKind.DUPLICATE_BAR
        AcknowledgedKind.NON_BAR -> ObservedEvidenceKind.NON_BAR
    }

    private fun qualityReason(rejection: EvidenceRejection) = when (rejection) {
        EvidenceRejection.INVALID_INPUT -> QualityReason.INVALID_FIELD
        EvidenceRejection.INVALID_TIMESTAMP -> QualityReason.INVALID_TIMESTAMP
        EvidenceRejection.UNRESOLVED_PARENT -> QualityReason.UNRESOLVED_PARENT
        EvidenceRejection.UPDATE_ORDERED_BEFORE_ORIGINAL -> QualityReason.UPDATE_ORDERED_BEFORE_ORIGINAL
        EvidenceRejection.AMBIGUOUS_REVISION_ORDER -> QualityReason.AMBIGUOUS_REVISION_ORDER
        EvidenceRejection.CONTRADICTORY_PROVIDER_CONTENT -> QualityReason.CONTRADICTORY_PROVIDER_CONTENT
        EvidenceRejection.ORIGINAL_REDELIVERED_AFTER_CORRECTION -> QualityReason.ORIGINAL_REDELIVERED_AFTER_CORRECTION
        EvidenceRejection.SUPERSEDED_UPDATE_REDELIVERED -> QualityReason.SUPERSEDED_UPDATE_REDELIVERED
        EvidenceRejection.LATE_EVIDENCE_WOULD_REWRITE_COMMITTED -> QualityReason.LATE_EVIDENCE_WOULD_REWRITE_COMMITTED
        EvidenceRejection.AMBIGUOUS_CROSS_SESSION_ORDER -> QualityReason.AMBIGUOUS_CROSS_SESSION_ORDER
        EvidenceRejection.BAR_HISTORY_CAPACITY -> QualityReason.BAR_HISTORY_CAPACITY
        EvidenceRejection.HISTORY_NOT_PROVABLE -> QualityReason.HISTORY_NOT_PROVABLE
        EvidenceRejection.PROVIDER_ID_CONFLICT -> QualityReason.PROVIDER_ID_CONFLICT
        EvidenceRejection.STORAGE_BUSY -> QualityReason.STORAGE_BUSY
        EvidenceRejection.IDENTICAL_RECEIPT_RETRY -> QualityReason.IDENTICAL_RECEIPT_RETRY
        EvidenceRejection.SESSION_SEQUENCE_CONFLICT -> QualityReason.SESSION_SEQUENCE_CONFLICT
        EvidenceRejection.EVIDENCE_AFTER_CUTOFF -> QualityReason.EVIDENCE_AFTER_CUTOFF
        EvidenceRejection.STORAGE_INTEGRITY -> QualityReason.STORAGE_INTEGRITY
        EvidenceRejection.STORAGE_FAILURE -> QualityReason.STORAGE_FAILURE
        EvidenceRejection.PERSISTENCE_UNCONFIRMED -> QualityReason.PERSISTENCE_UNCONFIRMED
    }
}
