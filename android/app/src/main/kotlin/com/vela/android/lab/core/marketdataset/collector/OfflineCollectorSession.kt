package com.vela.android.lab.core.marketdataset.collector

import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.ingestion.*
import com.vela.android.lab.core.marketdataset.quality.*

/**
 * One bounded offline session. Synchronous: no thread, timer, retry, socket or clock. The caller supplies
 * every time. A frame is processed atomically; durable sequences advance only after a committed frame, so a
 * rejected or control frame leaves no hole and its tentative positions are used by the next accepted frame.
 *
 * Two things are kept apart. The committed availability watermark is the latest availability of evidence this session,
 * or an earlier one of the same collector, actually changed storage with. A frame that declares an earlier one is
 * refused and recorded; equal availability is allowed. Offered, refused or unreadable input never moves it. Declared
 * times are otherwise only claims: they are recorded exactly as given, in the causal order in which the session
 * observed them, and quality reports use that order so a wrong clock cannot hide what happened. Receipt clock
 * regressions are recorded but not refused, and older event times are ordinary out-of-order data.
 *
 * No time is admitted against a trusted clock: committed evidence claiming a far future availability closes this
 * collector to earlier evidence. Nothing here covers another collector, writer or process, or survives a restart.
 *
 * A write has one of three kinds of outcome. Confirmed commit: sequences, watermark and counters advance. Confirmed
 * refusal or rollback: nothing advances. Unknown: nothing advances and nothing is claimed either way, the session
 * fails and raises a barrier that no timestamp, session or call can lift. A state change nobody asked for, or a writer
 * that answers that it is blocked, raises the same barrier.
 */
class OfflineCollectorSession internal constructor(
    val request: CollectorSessionRequest,
    private val writer: ValidatedEvidenceWriter,
    private val limits: CollectorLimits,
    val startedAt: MarketTimestamp,
    availabilityFloor: MarketTimestamp?,
) {
    private class Queued(val ordinal: Long, val input: CollectorInput, val position: Long, val clockRegression: Boolean,
        val availabilityRegression: Boolean) {
        val claimedAt: MarketTimestamp = maxOf(input.receivedAt, input.availableAt)
        val earliestClaimedAt: MarketTimestamp = minOf(input.receivedAt, input.availableAt)
    }

    /** The processing of one queued frame: when it was decided and whether committed evidence had passed it by then. */
    private class Decision(val item: Queued, val sequence: Long, val behind: Boolean)

    private var current = checkNotNull(CollectorStateMachine.next(CollectorState.IDLE, CollectorEvent.START))
    private val queue = ArrayDeque<Queued>()
    private var queuedChars = 0
    private val frames = mutableListOf<ObservedFrame>()
    private val signals = mutableListOf<ObservedSignal>()
    private val diagnostics = mutableListOf<CollectorDiagnostic>()
    private val latestEventTimes = HashMap<Pair<String, RawMarketEventType>, MarketTimestamp>()
    private val identity = Any()
    private var observations = 0L
    private var latestReceivedAt: MarketTimestamp? = null
    private var committedWatermark: MarketTimestamp? = availabilityFloor
    private var rejectedDetailTruncated = false
    private var reconciliationFrames = 0L
    private var unconfirmedFrames = 0L
    /** Written once. Nothing sets it back to null. */
    private var barrier: ReconciliationBarrier? = null
    private var activatedAt: MarketTimestamp? = null
    private var activatedPosition: Long? = null
    private var endedAt: MarketTimestamp? = null
    private var endedPosition: Long? = null
    private var endedKnownAt: Long? = null
    private var failure: QualityReason? = null
    private var firstUnrecordedAt: MarketTimestamp? = null
    private var firstUnrecordedPosition: Long? = null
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

    /** Ended with no delivery in flight: neither its state nor its barrier can change any more. */
    internal val settled: Boolean get() = synchronized(this) { current.terminal && inFlight == 0 }

    /** The latest availability of evidence that changed storage, including what earlier sessions committed. */
    internal val committedAvailability: MarketTimestamp? get() = synchronized(this) { committedWatermark }

    /** Not null once this session established that nothing more may be written. */
    val reconciliationBarrier: ReconciliationBarrier? get() = synchronized(this) { barrier }

    @Synchronized fun activate(at: MarketTimestamp): CollectorTransition =
        transition(CollectorEvent.ACTIVATE) { activatedAt = at; activatedPosition = observe() }

    @Synchronized fun connectionLost(at: MarketTimestamp): CollectorTransition =
        transition(CollectorEvent.CONNECTION_LOST) {
            interruptions++
            connectionDown = true
            val here = observe()
            signal(at, ObservedSignalKind.CONNECTION_LOST, here, here)
        }

    /** Returns to COLLECTING after any degradation. Counters, diagnostics and quality problems remain. */
    @Synchronized fun recover(at: MarketTimestamp): CollectorTransition =
        transition(CollectorEvent.RECOVER) {
            if (connectionDown) {
                val here = observe()
                signal(at, ObservedSignalKind.CONNECTION_RECOVERED, here, here)
            }
            connectionDown = false
        }

    @Synchronized fun offer(input: CollectorInput): CollectorOffer {
        val ordinal = offered++
        val position = observe()
        val regression = latestReceivedAt?.let { input.receivedAt < it } == true
        if (!regression) latestReceivedAt = input.receivedAt
        val behind = behind(input)
        fun refuse(status: CollectorOfferStatus, reason: QualityReason): CollectorOffer {
            val earliest = minOf(input.receivedAt, input.availableAt)
            val frame = ObservedFrame(maxOf(input.receivedAt, input.availableAt), ObservedDisposition.REJECTED, reason,
                clockRegression = regression, availabilityRegression = behind, position = position,
                earliestClaimedAt = earliest)
            if (hasRoom()) record(ordinal, frame, input) else unrecorded(earliest, position)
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
        queue.addLast(Queued(ordinal, input, position, regression, behind))
        queuedChars += input.text.length
        return CollectorOffer(ordinal, CollectorOfferStatus.QUEUED)
    }

    /**
     * null when there is nothing to process, the session no longer processes input, or the call comes from inside a
     * delivery still in flight: one delivery is decided and recorded before the next starts.
     */
    @Synchronized fun processNext(): CollectorFrameResult? {
        if (inFlight > 0) return null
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
        if (current == CollectorState.STOPPING && (queue.isNotEmpty() || inFlight > 0)) {
            return CollectorTransition.REJECTED_PENDING_INPUT
        }
        // A writer shared with another collector may have been blocked meanwhile: such an end never reads healthy.
        val writerBlocked = current == CollectorState.STOPPING && writerBlocked()
        return transition(CollectorEvent.COMPLETE_STOP) {
            endedAt = at
            val here = observe()
            endedPosition = here
            endedKnownAt = here
            if (writerBlocked) {
                block(QualityReason.RECONCILIATION_PENDING)
                // At most one per session, like a termination: always observable.
                signals += ObservedSignal(at, ObservedSignalKind.RECONCILIATION_PENDING, here, here)
            }
        }
    }

    /** Asks the writer whether it is blocked. A writer that cannot answer is treated as blocked. */
    private fun writerBlocked(): Boolean = try {
        writer.sessionAvailability(request.sessionId) == SessionAvailability.RECONCILIATION_REQUIRED
    } catch (_: RuntimeException) { true }

    private fun block(reason: QualityReason) {
        if (barrier == null) barrier = ReconciliationBarrier(request.sessionId, reason)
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
            outsideFrames, nextSequence, interruptions, providerErrors, unrecorded, reconciliationFrames, unconfirmedFrames),
        diagnostics.toList(), signals.map { ObservedSignal(it.at, it.kind) }, rejectedDetailTruncated, barrier)

    /** Everything observed so far. Capture it to evaluate the same observations again later. */
    @Synchronized fun observationBoundary(): ObservationBoundary =
        ObservationBoundary(identity, request.sessionId, observations, firstUnrecordedAt, firstUnrecordedPosition)

    /**
     * The current operational report: every observation up to the boundary, including refused input whatever time it
     * claims. Computed from memory only; it opens and reads nothing.
     */
    @Synchronized fun currentQualityReport(boundary: ObservationBoundary = observationBoundary()): DatasetQualityReport =
        if (boundary.owner !== identity) DatasetQualityEvaluator.unknownBoundary(qualityInput(observationBoundary()), null)
        else DatasetQualityEvaluator.evaluateCurrent(qualityInput(boundary), boundary.through)

    /**
     * A historical report: the boundary as of a claimed time. The cutoff alone does not fix the result, because input
     * observed later may claim an earlier time; pass a captured boundary to reproduce it. Computed from memory only.
     */
    @Synchronized fun qualityReport(cutoff: MarketTimestamp,
        boundary: ObservationBoundary = observationBoundary()): DatasetQualityReport =
        if (boundary.owner !== identity) DatasetQualityEvaluator.unknownBoundary(qualityInput(observationBoundary()), cutoff)
        else DatasetQualityEvaluator.evaluate(qualityInput(boundary), cutoff, boundary.through)

    private fun qualityInput(boundary: ObservationBoundary) = SessionQualityInput(request.sessionId, request.source,
        request.assetClass, request.symbols, startedAt, activatedAt, endedAt,
        frames + queue.map {
            ObservedFrame(it.claimedAt, ObservedDisposition.PENDING, clockRegression = it.clockRegression,
                availabilityRegression = it.availabilityRegression, position = it.position,
                earliestClaimedAt = it.earliestClaimedAt)
        },
        signals.toList(), boundary.earliestUnrecordedAt, activatedPosition, endedPosition, endedKnownAt,
        boundary.firstUnrecordedPosition)

    private fun observe(): Long = ++observations

    /** Only committed evidence orders availability: what was merely offered or refused never does. */
    private fun behind(input: CollectorInput): Boolean = committedWatermark?.let { input.availableAt < it } == true

    private fun advanceCommitted(availableAt: MarketTimestamp) {
        committedWatermark = committedWatermark?.let { maxOf(it, availableAt) } ?: availableAt
    }

    private fun transition(event: CollectorEvent, onApplied: () -> Unit): CollectorTransition {
        if (!apply(event)) return CollectorTransition.REJECTED_INVALID_STATE
        onApplied()
        return CollectorTransition.APPLIED
    }

    private fun apply(event: CollectorEvent): Boolean {
        current = CollectorStateMachine.next(current, event) ?: return false
        return true
    }

    /** anchor: the delivery whose processing ended the session; null when the caller ended it. */
    private fun terminate(at: MarketTimestamp, reason: QualityReason, kind: ObservedSignalKind,
        anchor: Long? = null): CollectorTransition =
        transition(CollectorEvent.FAIL) {
            val known = observe()
            val position = anchor ?: known
            failure = reason
            endedAt = at
            endedPosition = position
            endedKnownAt = known
            while (true) {
                val item = queue.removeFirstOrNull() ?: break
                discardedFrames++
                record(item.ordinal, ObservedFrame(item.claimedAt, ObservedDisposition.REJECTED,
                    QualityReason.DISCARDED_AT_TERMINATION, clockRegression = item.clockRegression,
                    decidedAt = maxOf(item.claimedAt, at), availabilityRegression = item.availabilityRegression,
                    position = item.position, decisionPosition = position, decisionKnownAt = known,
                    regressedWhenDecided = behind(item.input), earliestClaimedAt = item.earliestClaimedAt), item.input)
            }
            queuedChars = 0
            // At most one per session: the termination is always observable.
            signals += ObservedSignal(at, kind, position, known)
        }

    /** Queued and in-flight input already own a place in the bounded log, so their outcome is always recorded. */
    private fun hasRoom(): Boolean = frames.size + signals.size + queue.size + inFlight < limits.maxRecordedEvents

    private fun unrecorded(at: MarketTimestamp, position: Long) {
        unrecorded++
        firstUnrecordedAt = minOf(firstUnrecordedAt ?: at, at)
        firstUnrecordedPosition = minOf(firstUnrecordedPosition ?: position, position)
    }

    /** lostAt: the earliest time the signal belongs to, which marks the log as truncated from then if it does not fit. */
    private fun signal(at: MarketTimestamp, kind: ObservedSignalKind, position: Long, known: Long, lostAt: MarketTimestamp = at) {
        if (hasRoom()) signals += ObservedSignal(at, kind, position, known) else unrecorded(lostAt, position)
    }

    /** Callers either checked hasRoom() or record input that already owned a place. */
    private fun record(ordinal: Long, frame: ObservedFrame, input: CollectorInput) {
        frames += frame
        fun note(reason: QualityReason) {
            diagnostics += CollectorDiagnostic(ordinal, frame.claimedAt, reason, input.receivedAt, input.availableAt)
        }
        if (frame.clockRegression) note(QualityReason.CLOCK_REGRESSION)
        if ((frame.availabilityRegression || frame.regressedWhenDecided) &&
            frame.reason != QualityReason.AVAILABILITY_CLOCK_REGRESSION) {
            note(QualityReason.AVAILABILITY_CLOCK_REGRESSION)
        }
        frame.reason?.let(::note)
    }

    private fun record(decision: Decision, disposition: ObservedDisposition, reason: QualityReason? = null,
        receipts: List<ObservedReceipt> = emptyList(), rejectedBars: List<ObservedBarSlot> = emptyList(),
        truncated: Boolean = false) {
        val item = decision.item
        record(item.ordinal, ObservedFrame(item.claimedAt, disposition, reason, receipts, rejectedBars,
            clockRegression = item.clockRegression, availabilityRegression = item.availabilityRegression,
            rejectedBarsTruncated = truncated, position = item.position, decisionKnownAt = decision.sequence,
            regressedWhenDecided = decision.behind, earliestClaimedAt = item.earliestClaimedAt), item.input)
    }

    private fun process(item: Queued): CollectorFrameResult {
        val input = item.input
        // Judged now: evidence queued ahead of this frame may have committed since it was offered.
        val decision = Decision(item, observe(), behind(input))
        val inspection = try { writer.inspect(input.text, input.receivedAt, input.availableAt) }
        catch (_: RuntimeException) { return rejected(decision, QualityReason.UNREADABLE_FRAME, emptyList(), endsSession = true) }
        inspection.unreadable?.let {
            return rejected(decision, if (it == DatasetIngestionReason.LIMIT_EXCEEDED) QualityReason.FRAME_TOO_LARGE
                else QualityReason.UNREADABLE_FRAME, emptyList())
        }
        val controls = inspection.elements.filterIsInstance<InspectedElement.Control>()
        val invalid = inspection.elements.filterIsInstance<InspectedElement.Invalid>()
        val market = inspection.elements.filterIsInstance<InspectedElement.Market>()
        val providerError = controls.any { it.kind == DatasetControlKind.PROVIDER_ERROR }
        if (providerError) {
            providerErrors++
            // A provider error belongs to a cutoff from the earlier declared time, whether its signal fits or not.
            signal(item.claimedAt, ObservedSignalKind.PROVIDER_ERROR, item.position, decision.sequence, item.earliestClaimedAt)
        }
        val bars = market.filter { it.type == RawMarketEventType.BAR || it.type == RawMarketEventType.BAR_UPDATE }
            .filter { it.symbol in request.symbols }.map { ObservedBarSlot(it.symbol, it.eventTime) }
        if (decision.behind) return rejected(decision, QualityReason.AVAILABILITY_CLOCK_REGRESSION, bars)
        if (invalid.isNotEmpty()) return rejected(decision, invalidReason(invalid.map { it.reason }), bars)
        if (market.isEmpty()) {
            controlFrames++
            record(decision, ObservedDisposition.CONTROL)
            if (providerError) apply(CollectorEvent.DATA_PROBLEM)
            return CollectorFrameResult(item.ordinal, CollectorFrameDisposition.CONTROL, null, 0, null)
        }
        if (controls.isNotEmpty()) return rejected(decision, QualityReason.MIXED_CONTROL_AND_MARKET, bars)
        if (market.any { it.symbol !in request.symbols }) return rejected(decision, QualityReason.SYMBOL_OUT_OF_SCOPE, bars)
        if (nextSequence + market.size > limits.maxAcceptedReceipts) return rejected(decision, QualityReason.SESSION_CAPACITY, bars)

        val outcome = try {
            writer.write(request.sessionId, IngestSequence(nextSequence), item.ordinal.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                input.text, input.receivedAt, input.availableAt)
        } catch (_: RuntimeException) {
            EvidenceWriteResult.Unconfirmed
        } catch (failure: Throwable) {
            unconfirmed(decision)
            throw failure
        }
        return when (outcome) {
            is EvidenceWriteResult.Rejected -> when (outcome.rejection) {
                EvidenceRejection.PERSISTENCE_UNCONFIRMED -> unconfirmed(decision)
                EvidenceRejection.RECONCILIATION_PENDING -> {
                    block(QualityReason.RECONCILIATION_PENDING)
                    rejected(decision, QualityReason.RECONCILIATION_PENDING, bars, endsSession = true)
                }
                else -> rejected(decision, qualityReason(outcome.rejection), bars, outcome.rejection.endsSession)
            }
            is EvidenceWriteResult.Committed -> committed(decision, outcome, market.size)
            is EvidenceWriteResult.StateChanged -> reconciliationRequired(decision)
            EvidenceWriteResult.Unconfirmed -> unconfirmed(decision)
        }
    }

    /**
     * Whether the frame is stored is unknown. Nothing advances: no sequence, watermark or committed or rejected count.
     * The session ends and the barrier stays.
     */
    private fun unconfirmed(decision: Decision): CollectorFrameResult {
        val item = decision.item
        val reason = QualityReason.PERSISTENCE_UNCONFIRMED
        unconfirmedFrames++
        block(reason)
        record(decision, ObservedDisposition.UNCONFIRMED, reason)
        terminate(item.claimedAt, reason, ObservedSignalKind.SESSION_FAILED, item.position)
        return CollectorFrameResult(item.ordinal, CollectorFrameDisposition.UNCONFIRMED, reason, 0, null)
    }

    /** Storage changed in a way this session did not ask for: nothing is acknowledged and the session ends. */
    private fun reconciliationRequired(decision: Decision): CollectorFrameResult {
        val item = decision.item
        val reason = QualityReason.PERSISTENCE_RECONCILIATION_REQUIRED
        reconciliationFrames++
        block(reason)
        advanceCommitted(item.input.availableAt)
        record(decision, ObservedDisposition.RECONCILIATION, reason)
        terminate(item.claimedAt, reason, ObservedSignalKind.SESSION_FAILED, item.position)
        return CollectorFrameResult(item.ordinal, CollectorFrameDisposition.RECONCILIATION_REQUIRED, reason, 0, null)
    }

    private fun committed(decision: Decision, outcome: EvidenceWriteResult.Committed, expected: Int): CollectorFrameResult {
        val item = decision.item
        val first = nextSequence
        val contiguous = outcome.receipts.size == expected && outcome.receipts.withIndex().all { (index, receipt) ->
            receipt.position == IngestPosition(request.sessionId, IngestSequence(first + index))
        }
        // An acknowledgement that does not match the request says nothing reliable about what is stored.
        if (!contiguous) return unconfirmed(decision)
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
        advanceCommitted(item.input.availableAt)
        record(decision, ObservedDisposition.COMMITTED, receipts = receipts)
        return CollectorFrameResult(item.ordinal, CollectorFrameDisposition.COMMITTED, null, expected, first)
    }

    private fun rejected(decision: Decision, reason: QualityReason, bars: List<ObservedBarSlot>,
        endsSession: Boolean = false): CollectorFrameResult {
        val item = decision.item
        rejectedFrames++
        val named = bars.distinct()
        val retained = named.take(limits.maxRejectedBarSlots - retainedRejectedBars)
        retainedRejectedBars += retained.size
        val truncated = retained.size < named.size
        if (truncated) rejectedDetailTruncated = true
        record(decision, ObservedDisposition.REJECTED, reason, rejectedBars = retained, truncated = truncated)
        if (endsSession) {
            terminate(item.claimedAt, reason, ObservedSignalKind.SESSION_FAILED, item.position)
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
        EvidenceRejection.AVAILABILITY_CLOCK_REGRESSION -> QualityReason.AVAILABILITY_CLOCK_REGRESSION
        EvidenceRejection.HISTORY_NOT_PROVABLE -> QualityReason.HISTORY_NOT_PROVABLE
        EvidenceRejection.PROVIDER_ID_CONFLICT -> QualityReason.PROVIDER_ID_CONFLICT
        EvidenceRejection.STORAGE_BUSY -> QualityReason.STORAGE_BUSY
        EvidenceRejection.IDENTICAL_RECEIPT_RETRY -> QualityReason.IDENTICAL_RECEIPT_RETRY
        EvidenceRejection.SESSION_SEQUENCE_CONFLICT -> QualityReason.SESSION_SEQUENCE_CONFLICT
        EvidenceRejection.EVIDENCE_AFTER_CUTOFF -> QualityReason.EVIDENCE_AFTER_CUTOFF
        EvidenceRejection.STORAGE_INTEGRITY -> QualityReason.STORAGE_INTEGRITY
        EvidenceRejection.STORAGE_FAILURE -> QualityReason.STORAGE_FAILURE
        EvidenceRejection.PERSISTENCE_UNCONFIRMED -> QualityReason.PERSISTENCE_UNCONFIRMED
        EvidenceRejection.RECONCILIATION_PENDING -> QualityReason.RECONCILIATION_PENDING
    }
}
