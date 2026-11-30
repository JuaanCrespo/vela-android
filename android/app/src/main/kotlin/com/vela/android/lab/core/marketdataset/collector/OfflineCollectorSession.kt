package com.vela.android.lab.core.marketdataset.collector

import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.ingestion.*
import com.vela.android.lab.core.marketdataset.quality.*

/**
 * One bounded session. No thread, timer, retry, socket or clock of its own: the caller supplies every time and decides
 * which thread processes. A frame is processed atomically; durable sequences advance only after a committed frame, so a
 * rejected or control frame leaves no hole and its tentative positions are used by the next accepted frame.
 *
 * Two things are kept apart. The committed availability watermark is the latest availability of evidence this session,
 * or an earlier one of the same collector, actually changed storage with. A frame that declares an earlier one is
 * refused and recorded; equal availability is allowed. Offered, refused or unreadable input never moves it. Declared
 * times are otherwise only claims: they are recorded exactly as given, in the causal order in which the session
 * observed them, and quality reports use that order so a wrong clock cannot hide what happened. Receipt clock
 * regressions are recorded but not refused, and older event times are ordinary out-of-order data.
 *
 * With a [TimeAdmission], a receipt, availability or event time that trusted time does not admit is refused before it
 * is queued or written and moves nothing. Without one no time is checked against anything, which is only acceptable for
 * offline input: committed evidence claiming a far future availability then closes the collector to earlier evidence.
 *
 * A write has one of three kinds of outcome. Confirmed commit: sequences, watermark and counters advance. Confirmed
 * refusal or rollback: nothing advances. Unknown: nothing advances and nothing is claimed either way, the session
 * fails and raises a barrier that no timestamp, session or call can lift. A state change nobody asked for, or a writer
 * that answers that it is blocked, raises the same barrier.
 *
 * Concurrency. The session's lock is never held while the writer or a clock is called, and no call waits for another
 * call, so a writer may call back from any thread without deadlock. At most one batch is in flight: while it is, another
 * request to process answers with nothing, a stop cannot complete, and reports show its deliveries as pending. Offering
 * never waits for storage. Ending a session does not cancel a write in flight; its outcome is recorded when it returns.
 *
 * If anything escapes while the session changes, such as a JVM error, the session fails closed without allocating: it
 * raises its barrier, counts the interrupted deliveries as aborted and every later report is UNKNOWN. The error still
 * reaches the caller. Nothing here is durable.
 */
class OfflineCollectorSession internal constructor(
    val request: CollectorSessionRequest,
    private val writer: ValidatedEvidenceWriter,
    private val limits: CollectorLimits,
    val startedAt: MarketTimestamp,
    availabilityFloor: MarketTimestamp?,
    private val admission: TimeAdmission? = null,
) {
    private class Queued(val ordinal: Long, val input: CollectorInput, val position: Long, val clockRegression: Boolean,
        val availabilityRegression: Boolean) {
        val claimedAt: MarketTimestamp = maxOf(input.receivedAt, input.availableAt)
        val earliestClaimedAt: MarketTimestamp = minOf(input.receivedAt, input.availableAt)
    }

    /** The processing of one queued frame: when it was decided and whether committed evidence had passed it by then. */
    private class Decision(val item: Queued, val sequence: Long, val behind: Boolean)

    private class Candidate(val decision: Decision, val receipts: Int, val bars: List<ObservedBarSlot>)

    private sealed class Checked {
        class Decided(val result: CollectorFrameResult) : Checked()
        class Write(val candidate: Candidate) : Checked()
        /** Ends the session, after the deliveries ahead of it are written. */
        class Ends(val decision: Decision) : Checked()
        /** The batch is full: the delivery goes back to the head of the queue. */
        object Later : Checked()
    }

    private val lock = Any()
    // Everything below is guarded by lock.
    private var current = checkNotNull(CollectorStateMachine.next(CollectorState.IDLE, CollectorEvent.START))
    private val queue = ArrayDeque<Queued>()
    private var queuedChars = 0
    /** Taken from the queue and not yet decided: reported as pending. */
    private val taken = ArrayList<Queued>()
    private var processing = false
    private var completing = false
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
    /** Allocated in advance, so that failing closed needs no memory. */
    private val abortBarrier = ReconciliationBarrier(request.sessionId, QualityReason.PROCESSING_ABORTED)
    private var processingAborted = false
    private var abortedFrames = 0L
    /** Offered or taken input that is in no counter and not in the queue yet. */
    private var unsettled = 0L
    private var activatedAt: MarketTimestamp? = null
    private var activatedPosition: Long? = null
    private var endedAt: MarketTimestamp? = null
    private var endedPosition: Long? = null
    private var endedKnownAt: Long? = null
    private var failure: QualityReason? = null
    private var firstUnrecordedAt: MarketTimestamp? = null
    private var firstUnrecordedPosition: Long? = null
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
    private var inheritedInterruptions = 0L
    private var connectionDown = false
    private var providerErrors = 0L
    private var unrecorded = 0L

    val state: CollectorState get() = synchronized(lock) { current }

    /** Ended with no delivery in flight: neither its state nor its barrier can change any more. */
    internal val settled: Boolean get() = synchronized(lock) { current.terminal && !processing && !completing }

    /** The latest availability of evidence that changed storage, including what earlier sessions committed. */
    internal val committedAvailability: MarketTimestamp? get() = synchronized(lock) { committedWatermark }

    /** Not null once this session established that nothing more may be written. */
    val reconciliationBarrier: ReconciliationBarrier? get() = synchronized(lock) { barrier }

    fun activate(at: MarketTimestamp): CollectorTransition = changing {
        transition(CollectorEvent.ACTIVATE) { activatedAt = at; activatedPosition = observe() }
    }

    fun connectionLost(at: MarketTimestamp): CollectorTransition = changing {
        transition(CollectorEvent.CONNECTION_LOST) {
            interruptions++
            connectionDown = true
            val here = observe()
            signal(at, ObservedSignalKind.CONNECTION_LOST, here, here)
        }
    }

    /**
     * The connection was already lost when this continuation began: it starts degraded and records the loss, without
     * counting it as a further interruption.
     */
    internal fun inheritConnectionLoss(at: MarketTimestamp): CollectorTransition = changing {
        transition(CollectorEvent.CONNECTION_LOST) {
            inheritedInterruptions++
            connectionDown = true
            val here = observe()
            signal(at, ObservedSignalKind.CONNECTION_LOST, here, here)
        }
    }

    /** A delivery its predecessor accepted and never processed, with what that session observed of its clocks. */
    internal class HandedOver(val input: CollectorInput, val clockRegression: Boolean)

    /**
     * Gives up the queued deliveries, which a continuation takes over: they stop counting here. Call it only while
     * nothing is in flight.
     */
    internal fun surrender(): List<HandedOver> = changing {
        check(!processing && taken.isEmpty())
        val moved = queue.map { HandedOver(it.input, it.clockRegression) }
        offered -= moved.size
        queue.clear()
        queuedChars = 0
        moved
    }

    /**
     * Takes over what a predecessor gave up, in its order and without asking the clock again. committed: the latest
     * availability the predecessor committed. A session that has ended counts them as discarded.
     */
    internal fun adopt(deliveries: List<HandedOver>, committed: MarketTimestamp?): Unit = changing {
        committed?.let(::advanceCommitted)
        for (delivery in deliveries) {
            val input = delivery.input
            val ordinal = offered++
            val position = observe()
            if (!delivery.clockRegression && latestReceivedAt?.let { input.receivedAt > it } != false) {
                latestReceivedAt = input.receivedAt
            }
            val item = Queued(ordinal, input, position, delivery.clockRegression, behind(input))
            if (current.terminal) {
                discardedFrames++
                record(ordinal, ObservedFrame(item.claimedAt, ObservedDisposition.REJECTED,
                    QualityReason.DISCARDED_AT_TERMINATION, clockRegression = item.clockRegression,
                    availabilityRegression = item.availabilityRegression, position = position,
                    earliestClaimedAt = item.earliestClaimedAt), input)
            } else {
                queue.addLast(item)
                queuedChars += input.text.length
            }
        }
    }

    /** Returns to COLLECTING after any degradation. Counters, diagnostics and quality problems remain. */
    fun recover(at: MarketTimestamp): CollectorTransition = changing {
        transition(CollectorEvent.RECOVER) {
            if (connectionDown) {
                val here = observe()
                signal(at, ObservedSignalKind.CONNECTION_RECOVERED, here, here)
            }
            connectionDown = false
        }
    }

    /** Queues one delivery or refuses it, without waiting for storage. */
    fun offer(input: CollectorInput): CollectorOffer = offerJudged(input, judgeArrival(input))

    /** What trusted time says about a delivery as it arrives. Asked without holding any lock. */
    internal fun judgeArrival(input: CollectorInput): ClockRefusal? {
        var done = false
        try {
            val clock = admission?.let { judged { it.judgeArrival(input.receivedAt, input.availableAt) } }
            done = true
            return clock
        } finally { if (!done) abort() }
    }

    /** [offer] with a judgement already made. It calls nothing outside the session. */
    internal fun offerJudged(input: CollectorInput, clock: ClockRefusal?): CollectorOffer {
        var done = false
        try {
            val result = synchronized(lock) { accept(input, clock) }
            done = true
            return result
        } finally { if (!done) abort() }
    }

    private fun accept(input: CollectorInput, clock: ClockRefusal?): CollectorOffer {
        val ordinal = offered++
        unsettled++
        val position = observe()
        val regression = latestReceivedAt?.let { input.receivedAt < it } == true
        // A time that is not admitted moves nothing, so a wrong future receipt cannot mark every later one.
        if (!regression && clock == null) latestReceivedAt = input.receivedAt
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
            outsideFrames++; unsettled--
            return refuse(CollectorOfferStatus.NOT_COLLECTING,
                if (current == CollectorState.STARTING) QualityReason.INPUT_BEFORE_ACTIVATION else QualityReason.INPUT_AFTER_STOP)
        }
        val status = when {
            !hasRoom() -> CollectorOfferStatus.SESSION_CAPACITY to QualityReason.SESSION_CAPACITY
            input.text.length > MAX_FRAME_CHARS -> CollectorOfferStatus.FRAME_TOO_LARGE to QualityReason.FRAME_TOO_LARGE
            clock != null -> CollectorOfferStatus.CLOCK_NOT_ADMITTED to clockReason(clock)
            queue.size >= limits.maxQueuedFrames || queuedChars + input.text.length > limits.maxQueuedChars ->
                CollectorOfferStatus.OVERFLOW to QualityReason.QUEUE_OVERFLOW
            else -> null
        }
        if (status != null) {
            if (status.first == CollectorOfferStatus.CLOCK_NOT_ADMITTED) rejectedFrames++ else overflowFrames++
            unsettled--
            apply(CollectorEvent.DATA_PROBLEM)
            return refuse(status.first, status.second)
        }
        queue.addLast(Queued(ordinal, input, position, regression, behind))
        queuedChars += input.text.length
        unsettled--
        return CollectorOffer(ordinal, CollectorOfferStatus.QUEUED)
    }

    /**
     * null when there is nothing to process, the session no longer processes input, or another delivery is still in
     * flight: one batch is decided and recorded before the next starts.
     */
    fun processNext(): CollectorFrameResult? = processBatch(1).firstOrNull()

    /**
     * Processes one batch of up to [maxFrames] queued frames. A [BatchEvidenceWriter] commits the accepted ones in one
     * transaction; another writer is asked for at most one write per call. A batch ends early, leaving frames queued,
     * where the next one must wait for its outcomes or would exceed the writer's capacity. Empty under the conditions
     * in which [processNext] answers null, or when nothing is queued. Results are in delivery order.
     */
    fun processBatch(maxFrames: Int): List<CollectorFrameResult> {
        require(maxFrames >= 1)
        if (!synchronized(lock) { claim() }) return emptyList()
        var done = false
        try {
            val results = process(maxFrames)
            done = true
            return results
        } finally {
            // One step, so that nothing else starts between a failure and the barrier it raises.
            synchronized(lock) { if (!done) abortLocked(); processing = false }
        }
    }

    private fun claim(): Boolean {
        if (processing || completing || !accepting()) return false
        processing = true
        return true
    }

    private fun accepting() = current == CollectorState.COLLECTING || current == CollectorState.DEGRADED ||
        current == CollectorState.STOPPING

    private fun process(maxFrames: Int): List<CollectorFrameResult> {
        val batch = writer as? BatchEvidenceWriter
        val results = ArrayList<CollectorFrameResult>()
        val candidates = ArrayList<Candidate>()
        var receipts = 0
        // The latest availability among the candidates, which are not committed yet.
        var pending: MarketTimestamp? = null
        var ending: Decision? = null
        var handled = 0
        while (handled < maxFrames) {
            val decision = synchronized(lock) { take() } ?: break
            handled++
            val input = decision.item.input
            val inspection = try { writer.inspect(input.text, input.receivedAt, input.availableAt) }
            catch (_: RuntimeException) { null }
            val market = inspection?.elements?.filterIsInstance<InspectedElement.Market>().orEmpty()
            val clock = if (market.isEmpty()) null else admission?.let { admission ->
                judged { admission.judgeEvidence(input.receivedAt, input.availableAt, market.map { it.eventTime }) }
            }
            val checked = synchronized(lock) {
                check(decision, inspection, clock, receipts, batch?.maxBatchReceipts, pending)
            }
            when (checked) {
                is Checked.Decided -> results += checked.result
                is Checked.Write -> {
                    candidates += checked.candidate
                    receipts += checked.candidate.receipts
                    pending = maxOf(pending ?: input.availableAt, input.availableAt)
                    if (batch == null) break
                }
                is Checked.Ends -> { ending = checked.decision; break }
                Checked.Later -> break
            }
        }
        if (candidates.isNotEmpty()) results += write(candidates, batch)
        ending?.let { decision ->
            results += synchronized(lock) { rejected(decision, QualityReason.UNREADABLE_FRAME, emptyList(), endsSession = true) }
        }
        return results.sortedBy { it.ordinal }
    }

    private fun take(): Decision? {
        if (!accepting()) return null
        val item = queue.removeFirstOrNull() ?: return null
        queuedChars -= item.input.text.length
        unsettled++
        taken += item
        // Judged now: evidence queued ahead of this frame may have committed since it was offered.
        return Decision(item, observe(), behind(item.input))
    }

    /**
     * inspection == null: the writer could not inspect the frame at all. batched and pending describe the candidates
     * ahead of this frame in the same batch, which are not committed yet.
     *
     * A batch decides exactly as one write at a time would. So a frame joins pending candidates only when it will be
     * written with them and declares no earlier availability than they do; anything whose decision could depend on
     * their outcome goes back to the queue and is decided after they are settled.
     */
    private fun check(decision: Decision, inspection: FrameInspection?, clock: ClockRefusal?, batched: Int,
        batchCapacity: Int?, pending: MarketTimestamp?): Checked {
        // The session ended while the frame was inspected: nothing of it is written.
        if (current.terminal) return Checked.Decided(discarded(decision))
        val item = decision.item
        // Decided before anything is recorded, so a deferred frame leaves no trace until it is taken again.
        if (pending != null &&
            (item.input.availableAt < pending || !joins(decision, inspection, clock, batched, batchCapacity))) {
            putBack(item)
            return Checked.Later
        }
        if (inspection == null) return Checked.Ends(decision)
        inspection.unreadable?.let {
            return Checked.Decided(rejected(decision, if (it == DatasetIngestionReason.LIMIT_EXCEEDED)
                QualityReason.FRAME_TOO_LARGE else QualityReason.UNREADABLE_FRAME, emptyList()))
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
        fun refuse(reason: QualityReason) = Checked.Decided(rejected(decision, reason, bars))
        if (decision.behind) return refuse(QualityReason.AVAILABILITY_CLOCK_REGRESSION)
        if (invalid.isNotEmpty()) return refuse(invalidReason(invalid.map { it.reason }))
        if (market.isEmpty()) {
            controlFrames++
            settle(item)
            record(decision, ObservedDisposition.CONTROL)
            if (providerError) apply(CollectorEvent.DATA_PROBLEM)
            return Checked.Decided(CollectorFrameResult(item.ordinal, CollectorFrameDisposition.CONTROL, null, 0, null))
        }
        if (controls.isNotEmpty()) return refuse(QualityReason.MIXED_CONTROL_AND_MARKET)
        if (market.any { it.symbol !in request.symbols }) return refuse(QualityReason.SYMBOL_OUT_OF_SCOPE)
        if (clock != null) return refuse(clockReason(clock))
        if (nextSequence + batched + market.size > limits.maxAcceptedReceipts) return refuse(QualityReason.SESSION_CAPACITY)
        return Checked.Write(Candidate(decision, market.size, bars))
    }

    /** Whether a frame can be written in the batch already holding [batched] receipts. */
    private fun joins(decision: Decision, inspection: FrameInspection?, clock: ClockRefusal?, batched: Int,
        batchCapacity: Int?): Boolean {
        if (inspection == null || inspection.unreadable != null || decision.behind || clock != null) return false
        val market = inspection.elements.filterIsInstance<InspectedElement.Market>()
        return market.isNotEmpty() && market.size == inspection.elements.size &&
            market.all { it.symbol in request.symbols } &&
            nextSequence + batched + market.size <= limits.maxAcceptedReceipts &&
            (batchCapacity == null || batched + market.size <= batchCapacity)
    }

    private fun write(candidates: List<Candidate>, batch: BatchEvidenceWriter?): List<CollectorFrameResult> {
        val first = synchronized(lock) {
            // The session ended since these were checked: they are not written.
            if (current.terminal) return candidates.map { discarded(it.decision) }
            IngestSequence(nextSequence)
        }
        fun ordinal(candidate: Candidate) = candidate.decision.item.ordinal.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val outcomes: List<EvidenceWriteResult?> = try {
            if (batch == null) candidates.single().let { candidate ->
                val input = candidate.decision.item.input
                listOf(writer.write(request.sessionId, first, ordinal(candidate), input.text, input.receivedAt, input.availableAt))
            } else batch.writeBatch(request.sessionId, first, candidates.map { candidate ->
                val input = candidate.decision.item.input
                EvidenceDelivery(ordinal(candidate), input.text, input.receivedAt, input.availableAt)
            })
        } catch (_: RuntimeException) {
            candidates.map { EvidenceWriteResult.Unconfirmed }
        } catch (failure: Throwable) {
            synchronized(lock) { candidates.forEach { unconfirmed(it.decision) } }
            throw failure
        }
        return synchronized(lock) { conclude(candidates, outcomes) }
    }

    private fun conclude(candidates: List<Candidate>, outcomes: List<EvidenceWriteResult?>): List<CollectorFrameResult> {
        // An answer that does not account for every delivery says nothing reliable about any of them.
        if (outcomes.size != candidates.size) return candidates.map { unconfirmed(it.decision) }
        val results = ArrayList<CollectorFrameResult>()
        val later = ArrayList<Queued>()
        var unreliable = false
        for ((index, candidate) in candidates.withIndex()) {
            val decision = candidate.decision
            when (val outcome = outcomes[index]) {
                null -> if (current.terminal) results += discarded(decision) else later += decision.item
                is EvidenceWriteResult.Rejected -> results += when (outcome.rejection) {
                    EvidenceRejection.PERSISTENCE_UNCONFIRMED -> unconfirmed(decision)
                    EvidenceRejection.RECONCILIATION_PENDING -> {
                        block(QualityReason.RECONCILIATION_PENDING)
                        rejected(decision, QualityReason.RECONCILIATION_PENDING, candidate.bars, endsSession = true)
                    }
                    else -> rejected(decision, qualityReason(outcome.rejection), candidate.bars, outcome.rejection.endsSession)
                }
                is EvidenceWriteResult.Committed -> {
                    val expected = nextSequence
                    val contiguous = !unreliable && outcome.receipts.size == candidate.receipts &&
                        outcome.receipts.withIndex().all { (offset, receipt) ->
                            receipt.position == IngestPosition(request.sessionId, IngestSequence(expected + offset))
                        }
                    // An acknowledgement that does not match the request says nothing reliable about what is stored.
                    if (contiguous) results += committed(decision, outcome)
                    else { unreliable = true; results += unconfirmed(decision) }
                }
                is EvidenceWriteResult.StateChanged -> results += reconciliationRequired(decision)
                EvidenceWriteResult.Unconfirmed -> { unreliable = true; results += unconfirmed(decision) }
            }
        }
        // Reversed, so that putting each at the head keeps the delivery order.
        for (item in later.asReversed()) putBack(item)
        return results
    }

    /** Processes at most the frames queued when called. Stops early if the session fails or another batch is in flight. */
    fun drain(): List<CollectorFrameResult> {
        var remaining = synchronized(lock) { queue.size }
        val results = mutableListOf<CollectorFrameResult>()
        while (remaining > 0) {
            val done = processBatch(remaining)
            if (done.isEmpty()) break
            results += done
            remaining -= done.size
        }
        return results
    }

    fun requestStop(at: MarketTimestamp): CollectorTransition = changing { transition(CollectorEvent.REQUEST_STOP) { } }

    /** REJECTED_PENDING_INPUT while input is queued or in flight, or another completion is under way. */
    fun completeStop(at: MarketTimestamp): CollectorTransition {
        val asking = synchronized(lock) {
            if (current != CollectorState.STOPPING) return changeLocked { transition(CollectorEvent.COMPLETE_STOP) { } }
            if (completing || processing || queue.isNotEmpty()) return CollectorTransition.REJECTED_PENDING_INPUT
            completing = true
            true
        }
        var done = false
        try {
            // A writer shared with another collector may have been blocked meanwhile: such an end never reads healthy.
            val writerBlocked = asking && writerBlocked()
            val result = synchronized(lock) {
                completing = false
                if (writerBlocked) block(QualityReason.RECONCILIATION_PENDING)
                transition(CollectorEvent.COMPLETE_STOP) {
                    endedAt = at
                    val here = observe()
                    endedPosition = here
                    endedKnownAt = here
                    if (writerBlocked) {
                        // At most one per session, like a termination: always observable.
                        signals += ObservedSignal(at, ObservedSignalKind.RECONCILIATION_PENDING, here, here)
                    }
                }
            }
            done = true
            return result
        } finally { if (!done) synchronized(lock) { abortLocked(); completing = false } }
    }

    /** Asks the writer whether it is blocked. A writer that cannot answer is treated as blocked. */
    private fun writerBlocked(): Boolean = try {
        writer.sessionAvailability(request.sessionId) == SessionAvailability.RECONCILIATION_REQUIRED
    } catch (_: RuntimeException) { true }

    private fun block(reason: QualityReason) {
        if (barrier == null) barrier = ReconciliationBarrier(request.sessionId, reason)
    }

    /** Graceful stop: no new input, queued input is processed, then STOPPED unless processing failed. */
    fun stop(at: MarketTimestamp): CollectorStop {
        val requested = requestStop(at)
        if (requested != CollectorTransition.APPLIED) return CollectorStop(requested, emptyList())
        val results = drain()
        return CollectorStop(completeStop(at), results)
    }

    fun fail(at: MarketTimestamp): CollectorTransition = fail(at, QualityReason.SESSION_FAILED)

    /** Ends the session for [reason]. A reason that leaves storage unconfirmed raises the barrier. */
    internal fun fail(at: MarketTimestamp, reason: QualityReason): CollectorTransition = changing {
        if (reason == QualityReason.PERSISTENCE_UNCONFIRMED || reason == QualityReason.RECONCILIATION_PENDING) {
            block(reason)
        }
        terminate(at, reason, ObservedSignalKind.SESSION_FAILED)
    }

    /** Abrupt end without draining: every queued input is recorded as discarded. */
    fun interrupt(at: MarketTimestamp): CollectorTransition =
        changing { terminate(at, QualityReason.SESSION_INTERRUPTED, ObservedSignalKind.SESSION_INTERRUPTED) }

    fun snapshot(): CollectorSessionSnapshot = synchronized(lock) {
        CollectorSessionSnapshot(request.sessionId, current, startedAt, activatedAt, endedAt, failure, nextSequence,
            // Deliveries interrupted by an abort are counted as aborted, not as pending.
            queue.size + if (processingAborted) 0 else taken.size,
            CollectorCounters(offered, committedFrames, controlFrames, rejectedFrames, overflowFrames, discardedFrames,
                outsideFrames, nextSequence, interruptions, providerErrors, unrecorded, reconciliationFrames,
                unconfirmedFrames, abortedFrames, inheritedInterruptions),
            diagnostics.toList(), signals.map { ObservedSignal(it.at, it.kind) }, rejectedDetailTruncated, barrier,
            processingAborted)
    }

    /** Frames and events the bounded record holds or has reserved, and receipts acknowledged: how full the session is. */
    internal fun recordedEvents(): Int = synchronized(lock) { frames.size + signals.size + queue.size + taken.size }

    /** Everything observed so far. Capture it to evaluate the same observations again later. */
    fun observationBoundary(): ObservationBoundary = synchronized(lock) {
        ObservationBoundary(identity, request.sessionId, observations, firstUnrecordedAt, firstUnrecordedPosition,
            processingAborted)
    }

    /**
     * The current operational report: every observation up to the boundary, including refused input whatever time it
     * claims. Computed from memory only; it opens and reads nothing.
     */
    fun currentQualityReport(boundary: ObservationBoundary = observationBoundary()): DatasetQualityReport =
        synchronized(lock) {
            if (boundary.owner !== identity) DatasetQualityEvaluator.unknownBoundary(qualityInput(observationBoundary()), null)
            else DatasetQualityEvaluator.evaluateCurrent(qualityInput(boundary), boundary.through)
        }

    /**
     * A historical report: the boundary as of a claimed time. The cutoff alone does not fix the result, because input
     * observed later may claim an earlier time; pass a captured boundary to reproduce it. Computed from memory only.
     */
    fun qualityReport(cutoff: MarketTimestamp,
        boundary: ObservationBoundary = observationBoundary()): DatasetQualityReport = synchronized(lock) {
        if (boundary.owner !== identity) DatasetQualityEvaluator.unknownBoundary(qualityInput(observationBoundary()), cutoff)
        else DatasetQualityEvaluator.evaluate(qualityInput(boundary), cutoff, boundary.through)
    }

    private fun qualityInput(boundary: ObservationBoundary) = SessionQualityInput(request.sessionId, request.source,
        request.assetClass, request.symbols, startedAt, activatedAt, endedAt,
        frames + (taken + queue).map {
            ObservedFrame(it.claimedAt, ObservedDisposition.PENDING, clockRegression = it.clockRegression,
                availabilityRegression = it.availabilityRegression, position = it.position,
                earliestClaimedAt = it.earliestClaimedAt)
        },
        signals.toList(), boundary.earliestUnrecordedAt, activatedPosition, endedPosition, endedKnownAt,
        boundary.firstUnrecordedPosition, boundary.processingAborted)

    private fun observe(): Long = ++observations

    /** Only committed evidence orders availability: what was merely offered or refused never does. */
    private fun behind(input: CollectorInput): Boolean = committedWatermark?.let { input.availableAt < it } == true

    private fun advanceCommitted(availableAt: MarketTimestamp) {
        committedWatermark = committedWatermark?.let { maxOf(it, availableAt) } ?: availableAt
    }

    private inline fun judged(judge: () -> ClockRefusal?): ClockRefusal? =
        try { judge() } catch (_: RuntimeException) { ClockRefusal.TRUSTED_TIME_UNAVAILABLE }

    private fun <T> changeLocked(block: () -> T): T {
        var done = false
        try {
            val result = block()
            done = true
            return result
        } finally { if (!done) abortLocked() }
    }

    private fun <T> changing(block: () -> T): T = synchronized(lock) { changeLocked(block) }

    private fun abort() = synchronized(lock) { abortLocked() }

    /** Fails closed. It must not allocate: it also runs when the JVM has no memory left. */
    private fun abortLocked() {
        processingAborted = true
        // The interrupted deliveries stay listed as taken, so earlier boundaries keep reading them as pending.
        abortedFrames += unsettled
        unsettled = 0
        if (barrier == null) barrier = abortBarrier
        if (current != CollectorState.STOPPED && current != CollectorState.FAILED) current = CollectorState.FAILED
        if (failure == null) failure = QualityReason.PROCESSING_ABORTED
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

    /** The taken delivery now has its place in a counter. */
    private fun settle(item: Queued) {
        taken.remove(item)
        unsettled--
    }

    private fun putBack(item: Queued) {
        taken.remove(item)
        unsettled--
        queue.addFirst(item)
        queuedChars += item.input.text.length
    }

    private fun discarded(decision: Decision): CollectorFrameResult {
        val item = decision.item
        discardedFrames++
        settle(item)
        record(decision, ObservedDisposition.REJECTED, QualityReason.DISCARDED_AT_TERMINATION)
        return CollectorFrameResult(item.ordinal, CollectorFrameDisposition.REJECTED,
            QualityReason.DISCARDED_AT_TERMINATION, 0, null)
    }

    /** Queued and in-flight input already own a place in the bounded log, so their outcome is always recorded. */
    private fun hasRoom(): Boolean = frames.size + signals.size + queue.size + taken.size < limits.maxRecordedEvents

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

    /**
     * Whether the frame is stored is unknown. Nothing advances: no sequence, watermark or committed or rejected count.
     * The session ends and the barrier stays.
     */
    private fun unconfirmed(decision: Decision): CollectorFrameResult {
        val item = decision.item
        val reason = QualityReason.PERSISTENCE_UNCONFIRMED
        unconfirmedFrames++
        block(reason)
        settle(item)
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
        settle(item)
        record(decision, ObservedDisposition.RECONCILIATION, reason)
        terminate(item.claimedAt, reason, ObservedSignalKind.SESSION_FAILED, item.position)
        return CollectorFrameResult(item.ordinal, CollectorFrameDisposition.RECONCILIATION_REQUIRED, reason, 0, null)
    }

    private fun committed(decision: Decision, outcome: EvidenceWriteResult.Committed): CollectorFrameResult {
        val item = decision.item
        val first = nextSequence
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
        nextSequence += outcome.receipts.size
        committedFrames++
        advanceCommitted(item.input.availableAt)
        settle(item)
        record(decision, ObservedDisposition.COMMITTED, receipts = receipts)
        return CollectorFrameResult(item.ordinal, CollectorFrameDisposition.COMMITTED, null, receipts.size, first)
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
        settle(item)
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

    private fun clockReason(refusal: ClockRefusal) = when (refusal) {
        ClockRefusal.TRUSTED_TIME_UNAVAILABLE, ClockRefusal.TRUSTED_TIME_STALE, ClockRefusal.TRUSTED_TIME_UNCERTAIN,
        ClockRefusal.ELAPSED_CLOCK_REGRESSION -> QualityReason.TRUSTED_TIME_UNAVAILABLE
        ClockRefusal.RECEIPT_IN_FUTURE, ClockRefusal.RECEIPT_TOO_OLD -> QualityReason.RECEIPT_TIME_NOT_ADMITTED
        ClockRefusal.AVAILABILITY_IN_FUTURE -> QualityReason.AVAILABILITY_TIME_NOT_ADMITTED
        ClockRefusal.EVENT_IN_FUTURE -> QualityReason.EVENT_TIME_NOT_ADMITTED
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
        EvidenceRejection.CLOCK_NOT_ADMITTED -> QualityReason.CLOCK_NOT_ADMITTED
        EvidenceRejection.DATASET_CAPACITY -> QualityReason.DATASET_CAPACITY
    }
}
