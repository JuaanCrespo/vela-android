package com.vela.android.lab.core.marketdataset.durable

import com.vela.android.lab.core.marketdataset.collector.*
import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.ingestion.BatchEvidenceWriter
import com.vela.android.lab.core.marketdataset.ingestion.DatasetAdapterConfig
import com.vela.android.lab.core.marketdataset.integrity.*
import com.vela.android.lab.core.marketdataset.quality.DatasetQualityEvaluator
import com.vela.android.lab.core.marketdataset.quality.QualityReason
import com.vela.android.lab.core.marketdataset.readiness.*
import com.vela.android.lab.core.marketdataset.storage.IngestSessionRegistration

/**
 * Bounds of a durable collection. A session holds a bounded record in memory; before it is full the collection continues
 * in a new session, so a run of any length keeps at most two sessions' records.
 */
data class DurableCollectorLimits(
    val session: CollectorLimits = CollectorLimits(maxQueuedFrames = 256, maxQueuedChars = 1_048_576,
        maxRecordedEvents = 8_192, maxAcceptedReceipts = 16_384, batched = true),
    val maxBatchFrames: Int = 256,
    val rotateAtRecordedEvents: Int = 7_000,
    val rotateAtReceipts: Long = 8_000,
    /** Segments one run may use. Beyond it the last session runs to its capacity and refuses the rest. */
    val maxSegments: Int = 100_000,
) {
    init {
        require(session.batched && maxBatchFrames in 1..session.maxQueuedFrames && maxSegments >= 1 &&
            rotateAtRecordedEvents in 1..(session.maxRecordedEvents - session.maxQueuedFrames) &&
            rotateAtReceipts in 1L..session.maxAcceptedReceipts.toLong())
    }
}

enum class DurableStartRefusal {
    ALREADY_COLLECTING,
    /** Only natively collected datasets receive new evidence. */
    IMPORTED_DATASET,
    /** The dataset is not verified and ready: recovery, reconciliation or review comes first. */
    DATASET_NOT_READY,
    CLOCK_UNAVAILABLE,
    /** The collector refused the request itself. */
    REQUEST_REFUSED,
    /** The start could not be recorded durably, so nothing was started. */
    NOT_RECORDED,
    /** Another consumer call is in progress. Nothing was done: ask again. */
    BUSY,
    /**
     * A stop or an interruption arrived while starting: nothing is collecting. A session that had already been recorded
     * was ended; otherwise nothing was recorded.
     */
    TERMINATED_WHILE_STARTING,
    /** The dataset has no room for another session within what its verifiers accept. */
    CAPACITY_EXHAUSTED,
}

sealed class DurableStart {
    data class Started(val session: IngestSessionId) : DurableStart()
    data class Refused(val reason: DurableStartRefusal, val request: CollectorStartRejection? = null) : DurableStart()
}

/** Where a collection is. [STOPPED] is only ever said of an end that is durably recorded. */
enum class CollectorPhase {
    IDLE, STARTING, ACTIVE,
    /** Still collecting, while it moves to a new session. */
    ROTATING,
    /** A stop or an interruption was recorded and has not begun to be carried out. */
    STOP_REQUESTED,
    /** Ending, with the end not yet recorded. */
    STOPPING,
    STOPPED,
    /** Ended by an interruption or a failure. */
    FAILED,
    /** The run ended without a recorded end: recovery, after any reconciliation, is required. */
    RECONCILIATION_REQUIRED,
}

/**
 * What one processing call did. frames: the results of the session that was continued, when one was, then of the active
 * one. rotatedFrom: a session that was closed and continued. ended: the run ended during the call. recorded: false when
 * something that should have been recorded durably could not be. busy: another consumer call was in progress, so
 * nothing was done. capacityExhausted: the run ended because the dataset has no room for what it had to record.
 */
data class DurableBatch(val frames: List<CollectorFrameResult>, val rotatedFrom: IngestSessionId?,
    val ended: Boolean, val recorded: Boolean, val busy: Boolean = false, val capacityExhausted: Boolean = false)

/**
 * state: the session's state, never STOPPED unless that end is recorded; null when nothing ever collected. recorded:
 * the end of the run is durably recorded, or there was nothing to end. busy: another consumer call is in progress; the
 * request is recorded and that call carries it out before it returns. phase: where the collection is after this call.
 */
data class DurableStop(val state: CollectorState?, val frames: List<CollectorFrameResult>, val recorded: Boolean,
    val busy: Boolean = false, val phase: CollectorPhase = CollectorPhase.IDLE)

/**
 * What the running collection knows about its connection. connected null: nothing was reported. waiting: changes taken
 * that are not yet recorded. unrecorded: changes of the active session that never will be, which its diagnostics count.
 */
data class ConnectionStatus(val connected: Boolean?, val waiting: Int, val unrecorded: Long)

/**
 * The runtime collection path, transport independent and without threads of its own. Nothing starts it: a caller
 * invokes [start] and [stop] explicitly, hands deliveries to [offer] and reports connection changes from any thread, and
 * calls [processBatch] from its own consumer thread. No network, service or background work exists here.
 *
 * A run is one explicit collection: it begins with [start], continues through as many sessions as it needs and ends
 * once. Lifecycle contract:
 *
 * - Consumer calls ([start], [processBatch], [recover] and the part of [stop] and [interrupt] that records an end) run
 *   one at a time and none waits for another: a second one, from any thread, answers busy at once.
 * - A stop or an interruption belongs to the run, not to a session, and is never lost. Its linearization point is the
 *   moment it is written on the run, under the one lock that also routes input and moves a run to a new session. From
 *   it on no delivery is accepted, no session is opened or announced, and after an interruption nothing still queued is
 *   written. Only an operation that had already passed the dataset's admission may still reach its outcome. A busy
 *   answer means the call in progress carries the request out before it returns.
 * - A stop writes what was accepted before it; an interruption discards it. An interruption strengthens a stop, and a
 *   stop never weakens an interruption.
 * - A session that fails ends the run. A run continues only after the old session wrote what it held, with one
 *   operation that records the old end and the new session together.
 *
 * [offer], [connectionLost] and [connectionRecovered] never wait for storage. What is known about the connection belongs
 * to the run, and a new session begins in it. A change a session took waits in a bounded queue until a consumer call
 * records it, in order; one that cannot be recorded is counted in that session's diagnostics. A new run knows nothing
 * about the connection until it is told.
 *
 * A clock may call back without deadlock. Sessions, their ends and their diagnostics are recorded in the dataset; a
 * process that dies leaves its session without an end, which blocks the next start until it is recovered explicitly. If
 * anything escapes a consumer call, such as a JVM error, the dataset is marked for review when that can still be
 * written, and the error reaches the caller; a request already made is carried out by the next consumer call.
 */
class DurableCollector internal constructor(
    private val dataset: DurableDataset,
    private val config: DatasetAdapterConfig,
    private val admission: TimeAdmission,
    private val limits: DurableCollectorLimits = DurableCollectorLimits(),
    private val writer: BatchEvidenceWriter = DurableEvidenceWriter(dataset, config, admission),
) {
    /** In order of strength: a request only ever raises it. */
    private enum class Termination { NONE, STOP, INTERRUPT }

    private class Change(val kind: SessionEventKind, val at: MarketTimestamp)

    /** One session of a run. */
    private class Segment(val request: CollectorSessionRequest, val session: OfflineCollectorSession, val number: Int) {
        val id: IngestSessionId get() = request.sessionId
        /** Connection changes not yet recorded, oldest first. Guarded by route. */
        val changes = ArrayDeque<Change>()
        /** Changes that never will be recorded. Guarded by route. */
        var unrecordedChanges = 0L
        /** What the predecessor counted while this session was being recorded. Consumer only. */
        var carried: DurableDiagnostics? = null
        var checkpointed: DurableDiagnostics? = null
        /** The final diagnostics were taken: nothing more is offered to it. Guarded by route. */
        var closed = false
    }

    /** One explicit collection. Everything in it is guarded by route unless noted. */
    private class Run(val request: CollectorSessionRequest) {
        var segment: Segment? = null
        var termination = Termination.NONE
        var requestedAt: MarketTimestamp? = null
        /** The strongest request an attempt to end the run has taken up. */
        var served = Termination.NONE
        /** The session about to be recorded, which a request keeps from being announced. */
        var announcing: IngestSessionId? = null
        var connected: Boolean? = null
        /** Changes reported before the first session existed. */
        val early = ArrayList<Change>()
        var earlyUnrecorded = 0L
        var rotating = false
        var settling = false
        val withdrawn = HashSet<IngestSessionId>()
        /** Consumer only. */
        var capacityExhausted = false
    }

    private class Last(val state: CollectorState, val recorded: Boolean)

    private class Ending(val frames: List<CollectorFrameResult>, val state: CollectorState, val recorded: Boolean,
        val over: Boolean)

    private class Step(val continuation: Segment?, val frames: List<CollectorFrameResult>, val recorded: Boolean)

    private sealed class Prepared {
        class Ready(val session: OfflineCollectorSession) : Prepared()
        class Refused(val reason: CollectorStartRejection) : Prepared()
    }

    private enum class Recorded { COMMITTED, NOT_WRITTEN, UNCONFIRMED, CAPACITY }

    /** Guards the run, which session receives input, and the claim. Nothing that waits is called while it is held. */
    private val route = Any()
    /** True while one consumer call is in progress. No call waits for it. */
    private var consuming = false
    private var run: Run? = null
    private var last: Last? = null
    @Volatile private var recovered = false
    /** Called, with nothing held, when a session has just begun to receive input. Only tests observe it. */
    internal var routed: ((IngestSessionId) -> Unit)? = null

    val currentSession: IngestSessionId? get() = synchronized(route) { run?.segment?.id }

    val phase: CollectorPhase get() = synchronized(route) { phaseLocked() }

    /** null: nothing is collecting. */
    fun connectionStatus(): ConnectionStatus? = synchronized(route) {
        run?.let {
            ConnectionStatus(it.connected, it.segment?.changes?.size ?: it.early.size,
                it.segment?.unrecordedChanges ?: it.earlyUnrecorded)
        }
    }

    private fun phaseLocked(): CollectorPhase {
        val current = run ?: return last.let {
            when {
                it == null -> CollectorPhase.IDLE
                !it.recorded -> CollectorPhase.RECONCILIATION_REQUIRED
                it.state == CollectorState.STOPPED -> CollectorPhase.STOPPED
                else -> CollectorPhase.FAILED
            }
        }
        val state = current.segment?.session?.state
        return when {
            current.settling -> CollectorPhase.STOPPING
            current.termination != Termination.NONE -> CollectorPhase.STOP_REQUESTED
            state == null -> CollectorPhase.STARTING
            state == CollectorState.FAILED -> CollectorPhase.FAILED
            state == CollectorState.STOPPING || state == CollectorState.STOPPED -> CollectorPhase.STOPPING
            current.rotating -> CollectorPhase.ROTATING
            else -> CollectorPhase.ACTIVE
        }
    }

    private fun claim(): Boolean = synchronized(route) {
        if (consuming) false else { consuming = true; true }
    }

    /** The run with a request still to be carried out. When there is none the claim is given up in the same step. */
    private fun unserved(): Run? = synchronized(route) {
        val current = run?.takeIf { it.segment != null && it.termination > it.served }
        if (current == null) consuming = false
        current
    }

    /**
     * Runs a consumer call whose claim is already held. Before giving it up, every request made meanwhile is carried
     * out: the last check and the release are one step, so a request is either seen here or finds the claim free.
     */
    private inline fun <T> consume(block: () -> T, carriedOut: (T, Ending) -> T): T {
        var released = false
        try {
            var result = block()
            while (true) {
                val pending = unserved() ?: break
                result = carriedOut(result, settle(pending, null))
            }
            released = true
            return result
        } finally { if (!released) synchronized(route) { consuming = false } }
    }

    fun start(request: CollectorSessionRequest, at: MarketTimestamp): DurableStart {
        val starting = synchronized(route) {
            if (consuming) return DurableStart.Refused(DurableStartRefusal.BUSY)
            if (run != null) return DurableStart.Refused(DurableStartRefusal.ALREADY_COLLECTING)
            consuming = true
            Run(request).also { run = it }
        }
        return consume({
            var started = false
            try {
                val result = guarded(request.sessionId) { begin(starting, at) }
                started = result is DurableStart.Started
                result
            } finally { if (!started) discard(starting) }
        }) { result, ending ->
            if (ending.over) DurableStart.Refused(DurableStartRefusal.TERMINATED_WHILE_STARTING) else result
        }
    }

    /** A run that never got a session leaves nothing behind. */
    private fun discard(starting: Run) {
        val withdrawn = synchronized(route) {
            if (run !== starting || starting.segment != null) return
            run = null
            starting.withdrawn.toList()
        }
        withdrawn.forEach(dataset::reinstate)
    }

    private fun begin(starting: Run, at: MarketTimestamp): DurableStart {
        fun refuse(reason: DurableStartRefusal, rejection: CollectorStartRejection? = null) =
            DurableStart.Refused(reason, rejection)
        val request = starting.request
        if (dataset.origin != DatasetOrigin.NATIVE) return refuse(DurableStartRefusal.IMPORTED_DATASET)
        val status = dataset.status()
        if (status.state != DurableState.READY || status.openSessions.isNotEmpty()) {
            return refuse(DurableStartRefusal.DATASET_NOT_READY)
        }
        if (status.capacityExhausted) return refuse(DurableStartRefusal.CAPACITY_EXHAUSTED)
        if (admission.readiness() != null) return refuse(DurableStartRefusal.CLOCK_UNAVAILABLE)
        if (!announce(starting, request.sessionId)) return refuse(DurableStartRefusal.TERMINATED_WHILE_STARTING)
        val session = when (val prepared = prepare(request, null, at)) {
            is Prepared.Refused -> return refuse(DurableStartRefusal.REQUEST_REFUSED, prepared.reason)
            is Prepared.Ready -> prepared.session
        }
        val reported = synchronized(route) { starting.early.toList() }
        val events = opening(session.request, null, at) + reported.mapIndexed { index, change ->
            SessionEvent(request.sessionId, 2L + index, change.kind, change.at, CONNECTION)
        }
        val outcome = dataset.commit(DurableOperation(OperationKind.SESSION_START, request.sessionId,
            sessions = listOf(IngestSessionRegistration(request.sessionId, request.source)), events = events))
        if (outcome !is CommitOutcome.Committed) {
            session.interrupt(at)
            return refuse(when ((outcome as? CommitOutcome.RolledBack)?.reason) {
                CommitRefusal.WITHDRAWN -> DurableStartRefusal.TERMINATED_WHILE_STARTING
                CommitRefusal.CAPACITY -> DurableStartRefusal.CAPACITY_EXHAUSTED
                else -> DurableStartRefusal.NOT_RECORDED
            })
        }
        synchronized(route) {
            val segment = Segment(session.request, session, 0)
            session.activate(at)
            // The session takes every change reported while starting; those not announced above wait to be recorded.
            starting.early.forEachIndexed { index, change ->
                apply(session, change)
                if (index >= reported.size) segment.changes.add(change)
            }
            segment.unrecordedChanges = starting.earlyUnrecorded
            if (segment.unrecordedChanges > 0 && starting.connected == false) session.connectionLost(at)
            starting.early.clear()
            starting.announcing = null
            starting.segment = segment
            carry(starting, session)
            last = null
        }
        routed?.invoke(request.sessionId)
        return DurableStart.Started(request.sessionId)
    }

    private fun scope(request: CollectorSessionRequest, predecessor: IngestSessionId?) = SessionScope(request.source,
        request.assetClass, request.symbols, admission.policy.version, DatasetQualityEvaluator.POLICY_VERSION.value,
        predecessor)

    private fun opening(request: CollectorSessionRequest, predecessor: IngestSessionId?, at: MarketTimestamp) = listOf(
        SessionEvent(request.sessionId, 0, SessionEventKind.STARTED, at, scope(request, predecessor).encode()),
        SessionEvent(request.sessionId, 1, SessionEventKind.ACTIVATED, at, "activated-v1"))

    /** Admits a session without recording anything. It asks the writer and the clock. */
    private fun prepare(request: CollectorSessionRequest, predecessor: IngestSessionId?,
        at: MarketTimestamp): Prepared {
        // The recorded scope is bounded, so a request that would not fit it is refused before anything starts.
        if (request.symbols.isEmpty() || scope(request, predecessor).encode().length > SessionEvent.MAX_DETAIL) {
            return Prepared.Refused(CollectorStartRejection.INVALID_SCOPE)
        }
        return when (val started = OfflineMarketCollector(writer, limits.session, admission).start(request, at)) {
            is CollectorStart.Rejected -> Prepared.Refused(started.reason)
            is CollectorStart.Started -> Prepared.Ready(started.session)
        }
    }

    /** Names the session about to be recorded, so that a later request withdraws it. false: one was already made. */
    private fun announce(current: Run, session: IngestSessionId): Boolean = synchronized(route) {
        if (current.termination != Termination.NONE) false else { current.announcing = session; true }
    }

    /** A session that takes over a run takes what was asked of it. Under route. */
    private fun carry(current: Run, session: OfflineCollectorSession) {
        val at = current.requestedAt ?: return
        if (current.termination == Termination.INTERRUPT) session.interrupt(at) else session.requestStop(at)
    }

    /** Hands one delivery to the active session without waiting for storage. null: nothing is collecting. */
    fun offer(input: CollectorInput): CollectorOffer? {
        val target = synchronized(route) { receiving() } ?: return null
        // Asked outside any lock; the judgement does not depend on which session receives the delivery.
        val clock = target.session.judgeArrival(input)
        return synchronized(route) { receiving()?.session?.offerJudged(input, clock) }
    }

    /**
     * The session that answers deliveries, so that every answer it gives is in its record. Under route.
     */
    private fun receiving(): Segment? = run?.segment?.takeIf { !it.closed }

    /**
     * Processes queued deliveries in one durable batch. Records the waiting connection changes, continues the run in a
     * new session first when the current one is nearly full, records diagnostics when something other than a clean
     * commit happened, and records the end of a run that a request or a failure ends.
     */
    fun processBatch(at: MarketTimestamp): DurableBatch {
        if (!claim()) return DurableBatch(emptyList(), null, false, true, busy = true)
        return consume({ batch(at) }) { done, ending ->
            done.copy(frames = done.frames + ending.frames, ended = done.ended || ending.over,
                recorded = done.recorded && ending.recorded)
        }
    }

    private fun batch(at: MarketTimestamp): DurableBatch {
        val nothing = DurableBatch(emptyList(), null, false, true)
        val (running, first) = synchronized(route) { run?.let { current -> current.segment?.let { current to it } } }
            ?: return nothing
        return guarded(first.id) {
            var recorded = journal(running, first)
            val frames = ArrayList<CollectorFrameResult>()
            var rotatedFrom: IngestSessionId? = null
            var current = first
            if (!over(running, current) && nearlyFull(current)) {
                val step = rotate(running, current, at)
                frames += step.frames
                recorded = step.recorded && recorded
                if (step.continuation != null) {
                    rotatedFrom = current.id
                    current = step.continuation
                }
            }
            if (!over(running, current)) {
                frames += current.session.processBatch(limits.maxBatchFrames)
                recorded = journal(running, current) && recorded
            }
            if (!over(running, current)) recorded = checkpoint(running, current, at) && recorded
            // A dataset that can no longer be written to ends the run, also when nothing is waiting to be written.
            if (!over(running, current) && dataset.status().state != DurableState.READY) {
                current.session.fail(at, QualityReason.RECONCILIATION_PENDING)
            }
            val ending = if (over(running, current)) settle(running, at) else null
            DurableBatch(frames + ending?.frames.orEmpty(), rotatedFrom, ending?.over == true,
                recorded && ending?.recorded != false, capacityExhausted = running.capacityExhausted)
        }
    }

    private fun over(current: Run, segment: Segment): Boolean =
        synchronized(route) { current.termination != Termination.NONE } || segment.session.state.terminal

    private fun nearlyFull(current: Segment): Boolean = current.number + 1 < limits.maxSegments &&
        (current.session.state == CollectorState.COLLECTING || current.session.state == CollectorState.DEGRADED) &&
        current.session.reconciliationBarrier == null &&
        (current.session.recordedEvents() >= limits.rotateAtRecordedEvents ||
            current.session.snapshot().nextSequence >= limits.rotateAtReceipts)

    /**
     * Continues the run in a new session. The old one first writes what it holds, still receiving input. Then one
     * operation records its end together with the new session, and only after that is confirmed does input move. A
     * request or a failure of the old session leaves no new session; a busy database leaves it for a later call.
     */
    private fun rotate(current: Run, old: Segment, at: MarketTimestamp): Step {
        synchronized(route) { current.rotating = true }
        try {
            val frames = old.session.drain()
            val recorded = journal(current, old)
            val unchanged = Step(null, frames, recorded)
            if (over(current, old)) return unchanged
            val number = old.number + 1
            val id = try { IngestSessionId("${current.request.sessionId.value}~$number") }
            catch (_: DatasetValidationException) { return unchanged }
            if (!announce(current, id)) return unchanged
            // A refusal here records nothing: the old session goes on, and its writes meet whatever caused it.
            val prepared = prepare(old.request.copy(sessionId = id), old.id, at) as? Prepared.Ready ?: return unchanged
            val next = Segment(prepared.session.request, prepared.session, number)
            val moved = handOver(current, old, next, at)
            return Step(next.takeIf { moved }, frames, recorded &&
                (moved || synchronized(route) { current.termination != Termination.NONE }))
        } finally {
            synchronized(route) { current.rotating = false; current.announcing = null }
        }
    }

    /**
     * One operation: the old session's waiting changes and its end, and the new session with the loss of connection it
     * inherits. false: not done. A confirmed refusal that may pass leaves the old session as it was; any other outcome
     * ends it.
     */
    private fun handOver(current: Run, old: Segment, next: Segment, at: MarketTimestamp): Boolean {
        var number = dataset.plan { store -> dataset.nextEventNumber(store, old.id) }
        if (number == null) {
            if (dataset.status().state != DurableState.READY) old.session.fail(at, QualityReason.RECONCILIATION_PENDING)
            return false
        }
        val (waiting, lost) = synchronized(route) { old.changes.toList() to (current.connected == false) }
        // The old session's final record. What it counts from here on is carried into the new one.
        val observed = diagnostics(old, closing = false)
        val closing = observed.copy(offered = observed.offered - observed.pendingFrames, pendingFrames = 0)
        val events = ArrayList<SessionEvent>()
        for (change in waiting) events += SessionEvent(old.id, number++, change.kind, change.at, CONNECTION)
        events += SessionEvent(old.id, number, SessionEventKind.ROTATED, at, closing.encode())
        events += opening(next.request, old.id, at)
        if (lost) events += SessionEvent(next.id, 2, SessionEventKind.CONNECTION_LOST, at, INHERITED)
        val outcome = dataset.commit(DurableOperation(OperationKind.SESSION_START, next.id,
            sessions = listOf(IngestSessionRegistration(next.id, next.request.source)), events = events,
            predecessor = old.id))
        if (outcome !is CommitOutcome.Committed) {
            when (recorded(outcome)) {
                Recorded.UNCONFIRMED -> old.session.fail(at, QualityReason.PERSISTENCE_UNCONFIRMED)
                Recorded.CAPACITY -> {
                    current.capacityExhausted = true
                    old.session.fail(at, QualityReason.DATASET_CAPACITY)
                }
                else -> when ((outcome as? CommitOutcome.RolledBack)?.reason) {
                    CommitRefusal.STORAGE_BUSY, CommitRefusal.WITHDRAWN -> Unit
                    null -> old.session.fail(at, QualityReason.RECONCILIATION_PENDING)
                    else -> old.session.fail(at, QualityReason.STORAGE_FAILURE)
                }
            }
            return false
        }
        synchronized(route) {
            repeat(waiting.size) { old.changes.removeFirst() }
            val handed = old.session.surrender()
            val since = diagnostics(old, closing = false) - closing
            next.carried = since.takeIf { it.offered > 0 || it.hasProblems }
            next.session.activate(at)
            val down = current.connected == false
            if (lost || down) next.session.inheritConnectionLoss(at)
            // Reported while the operation was being recorded.
            if (lost && !down) next.session.recover(at)
            next.changes.addAll(old.changes)
            old.changes.clear()
            current.segment = next
            current.announcing = null
            carry(current, next.session)
            next.session.adopt(handed, old.session.committedAvailability)
        }
        routed?.invoke(next.id)
        return true
    }

    /** The loss or recovery of the connection, taken by the run at once. Nothing is written on the caller's thread. */
    fun connectionLost(at: MarketTimestamp): CollectorTransition? =
        connection(Change(SessionEventKind.CONNECTION_LOST, at))

    fun connectionRecovered(at: MarketTimestamp): CollectorTransition? =
        connection(Change(SessionEventKind.CONNECTION_RECOVERED, at))

    /**
     * null: nothing is collecting. APPLIED: the run took the change; it is recorded later, by a consumer call, and
     * [connectionStatus] says whether it still waits. REJECTED_INVALID_STATE: nothing changed, because a loss was
     * already known, no loss was reported to recover from, or the session no longer takes changes.
     */
    private fun connection(change: Change): CollectorTransition? = synchronized(route) {
        val current = run ?: return null
        val lost = change.kind == SessionEventKind.CONNECTION_LOST
        if (if (lost) current.connected == false else current.connected != false) {
            return CollectorTransition.REJECTED_INVALID_STATE
        }
        val segment = current.segment
        if (segment == null) {
            if (current.early.size < MAX_WAITING_CHANGES) current.early.add(change) else current.earlyUnrecorded++
        } else {
            val transition = apply(segment.session, change)
            if (transition != CollectorTransition.APPLIED) return transition
            if (segment.changes.size < MAX_WAITING_CHANGES) segment.changes.add(change) else segment.unrecordedChanges++
        }
        current.connected = !lost
        CollectorTransition.APPLIED
    }

    private fun apply(session: OfflineCollectorSession, change: Change): CollectorTransition =
        if (change.kind == SessionEventKind.CONNECTION_LOST) session.connectionLost(change.at)
        else session.recover(change.at)

    /**
     * Records the waiting connection changes in order, until one cannot be recorded now. false: some still wait; one
     * refused for a passing reason is tried again by the next call.
     */
    private fun journal(current: Run, segment: Segment): Boolean {
        while (true) {
            val next = synchronized(route) { segment.changes.firstOrNull() } ?: return true
            if (!dataset.isCollecting(segment.id)) return false
            val result = record(segment.id, next.kind, next.at, CONNECTION)
            if (result != Recorded.COMMITTED) {
                distrust(current, segment, result, next.at)
                return false
            }
            synchronized(route) { segment.changes.removeFirst() }
        }
    }

    /** A record refused for capacity, or with an unknown outcome, ends the session: nothing more may follow it. */
    private fun distrust(current: Run, segment: Segment, result: Recorded, at: MarketTimestamp) {
        when (result) {
            Recorded.CAPACITY -> {
                current.capacityExhausted = true
                segment.session.fail(at, QualityReason.DATASET_CAPACITY)
            }
            Recorded.UNCONFIRMED -> segment.session.fail(at, QualityReason.PERSISTENCE_UNCONFIRMED)
            Recorded.NOT_WRITTEN, Recorded.COMMITTED -> Unit
        }
    }

    /**
     * The explicit stop: from this call on no delivery is accepted and no session is opened; what was accepted before is
     * written and the end is recorded.
     */
    fun stop(at: MarketTimestamp): DurableStop = terminate(Termination.STOP, at)

    /** Ends the run at once: nothing still queued is written, and every such delivery is recorded as discarded. */
    fun interrupt(at: MarketTimestamp): DurableStop = terminate(Termination.INTERRUPT, at)

    private fun terminate(asked: Termination, at: MarketTimestamp): DurableStop {
        var mine = false
        val target = synchronized(route) {
            val current = run ?: return DurableStop(last?.state?.let { if (last?.recorded == true) it
                else CollectorState.FAILED }, emptyList(), last?.recorded ?: true, phase = phaseLocked())
            request(current, asked, at)
            if (!consuming) { consuming = true; mine = true }
            current
        }
        if (!mine) return synchronized(route) {
            val state = target.segment?.session?.state ?: CollectorState.STARTING
            DurableStop(if (state == CollectorState.STOPPED) CollectorState.STOPPING else state, emptyList(), false,
                busy = true, phase = phaseLocked())
        }
        return consume({ answer(settle(target, at), emptyList()) }) { done, ending -> answer(ending, done.frames) }
    }

    private fun answer(ending: Ending, earlier: List<CollectorFrameResult>): DurableStop = DurableStop(
        if (ending.over && !ending.recorded) CollectorState.FAILED else ending.state, earlier + ending.frames,
        ending.recorded, phase = phase)

    /** The linearization point of a stop or an interruption. Under route; it calls nothing that waits. */
    private fun request(current: Run, asked: Termination, at: MarketTimestamp) {
        if (asked > current.termination) {
            current.termination = asked
            current.requestedAt = at
        }
        val interrupt = current.termination == Termination.INTERRUPT
        current.announcing?.let { dataset.withdraw(it, interrupt); current.withdrawn += it }
        val segment = current.segment ?: return
        if (interrupt) {
            // Ended first, so that a write refused as withdrawn finds a session that discards it.
            segment.session.interrupt(at)
            dataset.withdraw(segment.id, true)
            current.withdrawn += segment.id
        } else segment.session.requestStop(at)
    }

    /** Carries out what was asked of the run, or concludes what its session did by itself. Consumer only. */
    private fun settle(current: Run, failedAt: MarketTimestamp?): Ending {
        val (segment, asked, at) = synchronized(route) {
            current.served = current.termination
            current.settling = true
            Triple(checkNotNull(current.segment), current.termination, checkNotNull(current.requestedAt ?: failedAt))
        }
        try {
            return guarded(segment.id) {
                val session = segment.session
                var frames = emptyList<CollectorFrameResult>()
                when (asked) {
                    Termination.STOP -> {
                        session.requestStop(at)
                        frames = session.drain()
                        session.completeStop(at)
                    }
                    Termination.INTERRUPT -> session.interrupt(at)
                    Termination.NONE -> Unit
                }
                val state = session.state
                // A session that has not ended stays, so that another call can end it.
                if (!state.terminal) Ending(frames, state, false, false) else {
                    val recorded = conclude(current, segment, at)
                    finish(current, state, recorded)
                    Ending(frames, state, recorded, true)
                }
            }
        } finally { synchronized(route) { current.settling = false } }
    }

    /** Records the end of an ended session with its final diagnostics. A session whose end is not recorded is given up. */
    private fun conclude(current: Run, segment: Segment, at: MarketTimestamp): Boolean {
        journal(current, segment)
        if (segment.session.snapshot().failure == QualityReason.DATASET_CAPACITY) current.capacityExhausted = true
        val final = synchronized(route) {
            segment.closed = true
            diagnostics(segment, closing = true)
        }
        val kind = if (segment.session.state == CollectorState.FAILED) SessionEventKind.FAILED
            else SessionEventKind.STOPPED
        val recorded = record(segment.id, kind, at, final.encode()) == Recorded.COMMITTED
        if (!recorded) dataset.release(segment.id)
        // A delivery interrupted by a failure of the process itself, however it was met, is reviewed before anything else.
        if (final.processingAborted) dataset.requireReview(ReviewReason.PROCESSING_ABORTED, segment.id)
        return recorded
    }

    private fun finish(current: Run, state: CollectorState, recorded: Boolean) {
        val withdrawn = synchronized(route) {
            last = Last(state, recorded)
            if (run === current) run = null
            current.withdrawn.toList()
        }
        withdrawn.forEach(dataset::reinstate)
    }

    /** Recovers sessions that never ended, on explicit request. It starts nothing. */
    fun recover(at: MarketTimestamp): RecoveryOutcome {
        if (!claim()) return RecoveryOutcome.Refused(dataset.status(), emptyList())
        return consume({
            if (synchronized(route) { run } != null) RecoveryOutcome.Refused(dataset.status(), emptyList())
            else dataset.recoverInterruptedSessions(at).also { outcome ->
                if (outcome is RecoveryOutcome.Recovered) {
                    if (outcome.sessions.isNotEmpty()) recovered = true
                    synchronized(route) { last = null }
                }
            }
        }) { done, _ -> done }
    }

    /** Never waits for storage. runtimeApproved is false unless the caller holds an explicit approval. */
    fun readiness(runtimeApproved: Boolean = false, simulated: Boolean = false): CollectionReadinessSnapshot {
        val status = dataset.status()
        val session = when (phase) {
            CollectorPhase.IDLE -> null
            CollectorPhase.STARTING -> SessionReadiness.PREPARING
            CollectorPhase.ACTIVE -> SessionReadiness.ACTIVE
            CollectorPhase.ROTATING -> SessionReadiness.ROTATING
            CollectorPhase.STOP_REQUESTED -> SessionReadiness.STOP_REQUESTED
            CollectorPhase.STOPPING -> SessionReadiness.STOPPING
            CollectorPhase.STOPPED -> SessionReadiness.STOPPED
            CollectorPhase.FAILED, CollectorPhase.RECONCILIATION_REQUIRED -> SessionReadiness.FAILED
        }
        val readiness = when (status.state) {
            DurableState.READY -> DatasetReadiness.VERIFIED
            DurableState.OPEN_SESSIONS -> DatasetReadiness.RECOVERY_REQUIRED
            DurableState.UNRESOLVED_OPERATION -> DatasetReadiness.UNRESOLVED_OPERATION
            DurableState.REVIEW_REQUIRED -> DatasetReadiness.REVIEW_REQUIRED
            DurableState.INTEGRITY_VIOLATION -> DatasetReadiness.INTEGRITY_VIOLATION
            DurableState.CLOSED -> DatasetReadiness.UNAVAILABLE
        }
        return CollectionReadiness.assess(CollectionFacts(readiness, session, admission.readiness() == null,
            status.storedReceipts, status.lastReceivedAt, recovered, runtimeApproved, simulated,
            status.capacityExhausted))
    }

    /** The session's diagnostics as observed now. closing: changes still waiting never will be recorded. */
    private fun diagnostics(segment: Segment, closing: Boolean): DurableDiagnostics {
        val unrecorded = synchronized(route) {
            segment.unrecordedChanges + if (closing) segment.changes.size.toLong() else 0L
        }
        val snapshot = segment.session.snapshot()
        val counters = snapshot.counters
        val uncertain = snapshot.reconciliationBarrier?.reason.let {
            it == QualityReason.PERSISTENCE_UNCONFIRMED || it == QualityReason.PERSISTENCE_RECONCILIATION_REQUIRED ||
                it == QualityReason.RECONCILIATION_PENDING
        }
        val reasons = snapshot.diagnostics.groupingBy { it.reason }.eachCount().mapValues { it.value.toLong() }
        // A session ended for capacity says so, even when no delivery was refused for it.
        val capacity = if (snapshot.failure == QualityReason.DATASET_CAPACITY &&
            QualityReason.DATASET_CAPACITY !in reasons) mapOf(QualityReason.DATASET_CAPACITY to 1L) else emptyMap()
        val observed = DurableDiagnostics(counters.offered, counters.committedFrames, counters.controlFrames,
            counters.rejectedFrames, counters.overflowFrames, counters.discardedFrames, counters.outsideCollectionFrames,
            counters.acceptedReceipts, counters.connectionInterruptions, counters.providerErrors,
            counters.unrecordedEvents, counters.reconciliationFrames, counters.unconfirmedFrames, counters.abortedFrames,
            snapshot.pendingFrames.toLong(), reasons + capacity,
            counters.unrecordedEvents > 0 || snapshot.rejectedBarDetailTruncated, uncertain, snapshot.processingAborted,
            counters.inheritedInterruptions, unrecorded)
        return segment.carried?.let { observed + it } ?: observed
    }

    private fun record(session: IngestSessionId, kind: SessionEventKind, at: MarketTimestamp, detail: String): Recorded {
        // Without a verified read nothing is announced, so nothing of it is stored.
        val number = dataset.plan { store -> dataset.nextEventNumber(store, session) } ?: return Recorded.NOT_WRITTEN
        return recorded(dataset.commit(DurableOperation(OperationKind.SESSION_EVENT, session,
            events = listOf(SessionEvent(session, number, kind, at, detail)))))
    }

    private fun recorded(outcome: CommitOutcome): Recorded = when (outcome) {
        is CommitOutcome.Committed -> Recorded.COMMITTED
        CommitOutcome.Unknown -> Recorded.UNCONFIRMED
        is CommitOutcome.RolledBack ->
            if (outcome.reason == CommitRefusal.CAPACITY) Recorded.CAPACITY else Recorded.NOT_WRITTEN
        is CommitOutcome.Refused -> Recorded.NOT_WRITTEN
    }

    /** Records diagnostics when anything that is not a clean commit changed since the last record. */
    private fun checkpoint(current: Run, segment: Segment, at: MarketTimestamp): Boolean {
        val now = diagnostics(segment, closing = false)
        if (!now.hasProblems) return true
        fun problems(value: DurableDiagnostics) = value.copy(offered = 0, committedFrames = 0, controlFrames = 0,
            acceptedReceipts = 0, pendingFrames = 0)
        if (segment.checkpointed?.let(::problems) == problems(now)) return true
        val result = record(segment.id, SessionEventKind.CHECKPOINT, at, now.encode())
        if (result == Recorded.COMMITTED) segment.checkpointed = now else distrust(current, segment, result, at)
        return result == Recorded.COMMITTED
    }

    private companion object {
        const val MAX_WAITING_CHANGES = 64
        const val CONNECTION = "connection-v1"
        /** A loss the session began with, which is its predecessor's interruption. */
        const val INHERITED = "connection-v1;inherited"
    }

    private inline fun <T> guarded(session: IngestSessionId, block: () -> T): T {
        var done = false
        try {
            val result = block()
            done = true
            return result
        } finally {
            // Best effort: when even this cannot be written, the session stays without an end and recovery is required.
            if (!done) {
                // The original failure reaches the caller, whatever happens here.
                try { dataset.requireReview(ReviewReason.PROCESSING_ABORTED, session) } catch (_: Throwable) { }
            }
        }
    }
}
