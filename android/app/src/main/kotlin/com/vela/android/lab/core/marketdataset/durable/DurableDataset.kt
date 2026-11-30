package com.vela.android.lab.core.marketdataset.durable

import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.integrity.*
import com.vela.android.lab.core.marketdataset.storage.*
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * The single writing owner of one V2 dataset. Ownership is an operating system lock held until close; the owner count
 * in the reference records each acquisition. Opening verifies the whole dataset against the trusted reference.
 *
 * Commit protocol, in this order, every step durable before the next:
 *
 * 1. the operation, with its identity and the exact digests it adds, is recorded as pending in the reference;
 * 2. one database transaction, which first checks that no other connection committed since the last verification and
 *    that the ledger ends where the reference says, adds the rows and the ledger entry and commits;
 * 3. the new ledger tail is read back;
 * 4. one atomic replacement of the reference advances its anchor and clears the pending operation;
 * 5. only then is the operation acknowledged.
 *
 * Before step 1 an operation is refused, with nothing written, when it does not fit what the verifiers accept
 * ([DurableCapacity]), and, last, when it was withdrawn: no start of a withdrawn session and no evidence of one is
 * announced. An announced operation runs to its own outcome.
 *
 * The database and the reference are two stores without a common transaction. Any interruption leaves either the old
 * reference and nothing written, a pending operation that reconciliation decides from verified facts, or the finished
 * state. A pending operation is cleared on its own only after a confirmed rollback; otherwise only [resolve] clears it,
 * after [reconcile] established what is stored. Nothing is retried, rewritten or invented.
 *
 * Unresolved state survives: a new object, process or restart reads it from the reference and refuses to write.
 */
class DurableDataset private constructor(
    val datasetId: DatasetId,
    val origin: DatasetOrigin,
    private val store: MarketDatasetStore,
    private val references: TrustedReferenceStore,
    private val lease: AutoCloseable,
    initial: TrustedReference,
    private val capacity: DurableCapacity,
) : AutoCloseable {
    private var reference = initial
    private var closed = false
    private var violation: MarketTrustFailure? = null
    /** This owner no longer knows the outcome of something. Only a resolved reconciliation clears it. */
    private var halted = false
    /** True only while [commit] carries out the pending operation it recorded. */
    private var writing = false
    private var dataVersion = -1L
    private var open = LinkedHashSet<IngestSessionId>()
    private var receipts: Long? = null
    private var lastReceivedAt: MarketTimestamp? = null
    /** What the last verification counted, plus this owner's own commits. */
    private var sessionCount = 0L
    private var evidenceRows = 0L
    /** Sessions that no start, and sessions that no evidence, may be announced for any more. Never locked. */
    private val withdrawnStarts = Collections.newSetFromMap(ConcurrentHashMap<IngestSessionId, Boolean>())
    private val withdrawnEvidence = Collections.newSetFromMap(ConcurrentHashMap<IngestSessionId, Boolean>())
    /** Sessions this owner started and has not ended. */
    private val collecting = LinkedHashSet<IngestSessionId>()
    @Volatile private var published = DurableStatus(DurableState.UNRESOLVED_OPERATION, null, null, null, emptyList(), 0)
    internal var probe: ((CrashPoint) -> Unit)? = null

    /** The last established status. It never waits for a write in progress. */
    fun status(): DurableStatus = published

    private fun publish(): DurableStatus {
        val state = when {
            closed -> DurableState.CLOSED
            violation != null -> DurableState.INTEGRITY_VIOLATION
            // A pending operation this owner is carrying out now is not unresolved; it becomes so if it does not settle.
            halted || (reference.pending != null && !writing) -> DurableState.UNRESOLVED_OPERATION
            reference.review != null -> DurableState.REVIEW_REQUIRED
            open.any { it !in collecting } -> DurableState.OPEN_SESSIONS
            else -> DurableState.READY
        }
        val known = state != DurableState.INTEGRITY_VIOLATION && state != DurableState.UNRESOLVED_OPERATION
        // Room for one more session: its rows, the entry that records it and the entry that ends each open session.
        val exhausted = known && receipts != null && !fits(sessions = 1, rows = 2, entries = 2L + open.size)
        published = DurableStatus(state, violation, reference.pending?.operationId, reference.review?.reason, open.toList(),
            reference.anchor.generation, receipts.takeIf { known }, lastReceivedAt.takeIf { known }, writing, exhausted)
        return published
    }

    private fun halt() { halted = true; publish() }

    /** Whether that many more sessions, evidence rows and ledger entries are within what the verifiers accept. */
    private fun fits(sessions: Int, rows: Long, entries: Long): Boolean =
        reference.anchor.generation + entries <= capacity.generations && sessionCount + sessions <= capacity.sessions &&
            evidenceRows + rows <= capacity.evidenceRows

    private fun rows(operation: DurableOperation): Long = 2L * operation.sessions.size + operation.receipts.size +
        operation.revisions.sumOf { 1L + it.evidence.references.size + it.evidence.qualityFlags.size }

    /** An operation that only ends sessions uses the entry kept for it; any other must leave one per open session. */
    private fun fits(operation: DurableOperation): Boolean {
        val onlyEnds = operation.sessions.isEmpty() && operation.receipts.isEmpty() && operation.revisions.isEmpty() &&
            operation.events.all { it.kind.terminal }
        if (onlyEnds) return reference.anchor.generation + 1 <= capacity.generations
        val ends = operation.events.filter { it.kind.terminal }.map { it.session }.toSet()
        val starts = operation.events.filter { it.kind == SessionEventKind.STARTED }.map { it.session }
        return fits(operation.sessions.size, rows(operation), 1L + (open + starts - ends).size)
    }

    /**
     * Nothing more is announced as a start of this session and, with [evidence], as evidence of it. It never waits: an
     * operation already announced reaches its own outcome. Records of a session and of its end are not affected.
     */
    internal fun withdraw(session: IngestSessionId, evidence: Boolean) {
        withdrawnStarts.add(session)
        if (evidence) withdrawnEvidence.add(session)
    }

    /** Whoever withdrew a session is done with it and nothing writes for it any more. */
    internal fun reinstate(session: IngestSessionId) {
        withdrawnStarts.remove(session)
        withdrawnEvidence.remove(session)
    }

    private fun withdrawn(operation: DurableOperation): Boolean = when (operation.kind) {
        OperationKind.SESSION_START -> operation.sessionId in withdrawnStarts
        OperationKind.EVIDENCE -> operation.sessionId in withdrawnEvidence
        else -> false
    }

    private fun genesis() = CommitLedger.genesis(datasetId, MarketDatasetSchemaV2.FORMAT, MarketDatasetSchemaV2.fingerprint, origin)

    private fun dataVersionNow(): Long = store.query("SELECT data_version FROM pragma_data_version").single().number("data_version")

    private fun ledgerTail(): ReferenceAnchor = LedgerAudit.tail(store::query, genesis())

    /** Verifies the whole dataset against the stored reference. It repairs nothing and clears nothing. */
    @Synchronized fun verify(): DurableStatus {
        if (closed) return publish()
        val stored = adopt() ?: return publish()
        try {
            store.inTransaction {
                when (val audit = LedgerAudit(store::query, capacity.generations).run(stored)) {
                    is AuditResult.Broken -> violation = audit.violation
                    is AuditResult.Sound -> {
                        violation = null
                        dataVersion = dataVersionNow()
                        open = LinkedHashSet(audit.rows.openSessions)
                        collecting.retainAll(open)
                        receipts = audit.rows.receipts
                        lastReceivedAt = audit.rows.lastReceivedAt
                        sessionCount = audit.rows.sessions
                        evidenceRows = audit.rows.evidenceRows
                    }
                }
            }
        } catch (failure: MarketStorageException) {
            // A database that cannot be read has not been verified.
            if (failure.code == MarketStorageError.SQL_BUSY || failure.code == MarketStorageError.SQL_FAILURE) halted = true
            else violation = MarketTrustFailure.EVIDENCE_ALTERED
        }
        return publish()
    }

    /** The stored reference, which only this owner may have changed. null: it can no longer be trusted. */
    private fun adopt(): TrustedReference? {
        val loaded = references.load() as? ReferenceLoad.Loaded
        if (loaded == null || loaded.reference.datasetId != datasetId || loaded.reference.origin != origin) {
            violation = MarketTrustFailure.UNVERIFIABLE
            return null
        }
        // This owner's unconfirmed replacement may have published the next version. An earlier one was restored, and
        // anything else was written by someone else.
        val found = loaded.reference
        if (found.revision < reference.revision) {
            violation = MarketTrustFailure.ROLLED_BACK
            return null
        }
        if (found.revision > reference.revision + 1 || (found.revision == reference.revision && found != reference)) {
            violation = MarketTrustFailure.UNVERIFIABLE
            return null
        }
        reference = found
        return reference
    }

    private fun accepts(operation: DurableOperation): Boolean {
        if (closed || violation != null || halted || reference.pending != null) return false
        if (operation.kind == OperationKind.SESSION_RECOVERY) return operation.sessionId in open
        if (reference.review != null) return false
        return when (operation.kind) {
            // One collection at a time: only the session being continued may still be open.
            OperationKind.SESSION_START -> open.all { it == operation.predecessor && it in collecting }
            OperationKind.EVIDENCE, OperationKind.SESSION_EVENT -> operation.sessionId in collecting && operation.sessionId in open
            OperationKind.IMPORT -> origin != DatasetOrigin.NATIVE
            OperationKind.SESSION_RECOVERY -> false
        }
    }

    /** Runs the commit protocol for one operation. */
    @Synchronized internal fun commit(operation: DurableOperation): CommitOutcome {
        if (!accepts(operation)) return CommitOutcome.Refused(publish())
        val current = reference
        if (references.load() != ReferenceLoad.Loaded(current)) {
            // Only the owner writes the reference, so someone else did.
            violation = MarketTrustFailure.UNVERIFIABLE
            return CommitOutcome.Refused(publish())
        }
        // Decided by the one writer, on counts the transaction confirms are still those of the ledger.
        if (!fits(operation)) return CommitOutcome.RolledBack(CommitRefusal.CAPACITY)
        val generation = current.anchor.generation + 1
        val sessionDigests = operation.sessions.map { it.session to FullEnvelope.session(datasetId, it.session, it.source) }
        val receiptDigests = operation.receipts.map { it.ingestPosition to FullEnvelope.receipt(datasetId, it) }
        val revisionDigests = operation.revisions.map { it.revisionIdentity to FullEnvelope.revision(datasetId, it) }
        val eventDigests = operation.events.map {
            Triple(it.session, it.number, FullEnvelope.sessionEvent(datasetId, it.session, it.number, it.kind.name, it.at, it.detail))
        }
        val content = LedgerContent(sessionDigests, receiptDigests, revisionDigests, eventDigests)
        require(!content.isEmpty)
        val operationId = CommitLedger.operationId(datasetId, generation, current.anchor.head, operation.kind, content.digest)
        val head = CommitLedger.head(datasetId, generation, operation.kind, operationId, current.anchor.head, content.digest,
            content.sessionDigests.size.toLong(), content.receiptDigests.size.toLong(),
            content.revisionDigests.size.toLong(), content.eventDigests.size.toLong())
        val target = ReferenceAnchor(generation, head)
        val pending = PendingOperation(operationId, operation.kind, target, current.anchor.head, content.digest,
            operation.sessionId, operation.receipts.minOfOrNull { it.ingestPosition.sequence.value },
            content.sessionDigests, content.receiptDigests, content.revisionDigests, content.eventDigests)
        probe?.invoke(CrashPoint.BEFORE_PENDING)
        // Read last: a withdrawal made before this read keeps the operation from being announced at all.
        if (withdrawn(operation)) return CommitOutcome.RolledBack(CommitRefusal.WITHDRAWN)
        val prepared = current.next(pending = pending)
        // A replacement that throws leaves it unknown which record is stored.
        val written = try { references.replace(current, prepared) } catch (failure: Throwable) { halt(); throw failure }
        when (written) {
            ReferenceWrite.WRITTEN -> reference = prepared
            ReferenceWrite.NOT_WRITTEN -> return CommitOutcome.RolledBack(CommitRefusal.REFERENCE_NOT_WRITTEN)
            ReferenceWrite.CONFLICT -> {
                violation = MarketTrustFailure.UNVERIFIABLE
                return CommitOutcome.Refused(publish())
            }
            ReferenceWrite.UNKNOWN -> { halt(); return CommitOutcome.Unknown }
        }
        writing = true
        publish()
        // From here the pending operation is durable. Anything that escapes leaves it, and this owner, unresolved.
        var settled = false
        try {
            probe?.invoke(CrashPoint.AFTER_PENDING)
            try {
                probe?.invoke(CrashPoint.BEFORE_TRANSACTION)
                store.inTransaction { apply(operation, current.anchor, target, operationId, content) }
            } catch (failure: MarketStorageException) {
                // A rollback is established only by a failure raised before COMMIT. A busy database says so itself;
                // after any other such failure the ledger is also read back unchanged.
                if (!failure.commitUncertain &&
                    (failure.code == MarketStorageError.SQL_BUSY || unchanged(current.anchor)) && clear(prepared)) {
                    settled = true
                    return CommitOutcome.RolledBack(when (failure.code) {
                        MarketStorageError.SQL_BUSY -> CommitRefusal.STORAGE_BUSY
                        MarketStorageError.SEQUENCE_GAP, MarketStorageError.RECEIPT_CONFLICT,
                        MarketStorageError.SESSION_CONFLICT -> CommitRefusal.SEQUENCE_CONFLICT
                        else -> CommitRefusal.STORAGE_REJECTED
                    })
                }
                return CommitOutcome.Unknown
            }
            probe?.invoke(CrashPoint.AFTER_COMMIT)
            val stored = try { store.inTransaction { ledgerTail() } } catch (_: MarketStorageException) { null }
            if (stored != target) return CommitOutcome.Unknown
            probe?.invoke(CrashPoint.BEFORE_ANCHOR)
            val advanced = prepared.next(anchor = target, pending = null)
            if (references.replace(prepared, advanced) != ReferenceWrite.WRITTEN) return CommitOutcome.Unknown
            reference = advanced
            settled = true
            sessionCount += operation.sessions.size
            evidenceRows += rows(operation)
            receipts = receipts?.plus(operation.receipts.size)
            operation.receipts.maxOfOrNull { it.receivedAt }?.let { latest ->
                lastReceivedAt = maxOf(lastReceivedAt ?: latest, latest)
            }
            for (event in operation.events) {
                if (event.kind == SessionEventKind.STARTED) {
                    open.add(event.session)
                    if (operation.kind == OperationKind.SESSION_START) collecting.add(event.session)
                }
                if (event.kind.terminal) { open.remove(event.session); collecting.remove(event.session) }
            }
            writing = false
            publish()
            probe?.invoke(CrashPoint.AFTER_ANCHOR)
            return CommitOutcome.Committed(generation)
        } finally {
            writing = false
            if (!settled) halt() else publish()
        }
    }

    /** Inside the write transaction. */
    private fun apply(operation: DurableOperation, from: ReferenceAnchor, to: ReferenceAnchor,
        operationId: MarketFingerprint, content: LedgerContent) {
        // Rows verified earlier are still those rows only if no other connection committed since.
        demand(dataVersionNow() == dataVersion, MarketStorageError.DATA_INTEGRITY_ERROR, "CHANGED_BY_ANOTHER_CONNECTION")
        demand(ledgerTail() == from, MarketStorageError.DATA_INTEGRITY_ERROR, "LEDGER_MOVED")
        val generation = to.generation.toString()
        // The ledger counts every session it announces, so one that already exists cannot be announced again.
        demand(operation.sessions.all {
            store.strictRows("ingest_sessions", "WHERE session_id=?", listOf(it.session.value)).isEmpty()
        }, MarketStorageError.SESSION_CONFLICT)
        val result = store.appendWithin(MarketAppendBatch(operation.sessions, operation.receipts, operation.revisions), null,
            MarketRowExtras(
                session = { mapOf("generation" to generation) },
                receipt = { mapOf("generation" to generation, "envelope_fp" to FullEnvelope.receipt(datasetId, it).hex) },
                revision = { mapOf("generation" to generation, "envelope_fp" to FullEnvelope.revision(datasetId, it).hex) }))
        demand(result == MarketAppendResult(operation.receipts.size, 0, operation.revisions.size, 0),
            MarketStorageError.RECEIPT_CONFLICT, "NOT_EXACTLY_NEW")
        for (event in operation.events) {
            store.insertRow("session_events", linkedMapOf("session_id" to event.session.value,
                "event_number" to event.number.toString(), "kind" to event.kind.name,
                "claimed_sec" to event.at.epochSecond.toString(), "claimed_nano" to event.at.nanoAdjustment.toString(),
                "detail" to event.detail, "generation" to generation, "envelope_fp" to FullEnvelope.sessionEvent(datasetId,
                    event.session, event.number, event.kind.name, event.at, event.detail).hex))
        }
        store.insertRow("commit_ledger", linkedMapOf("generation" to generation, "operation_id" to operationId.hex,
            "operation_kind" to operation.kind.name, "previous_head" to from.head.hex, "content_digest" to content.digest.hex,
            "session_rows" to content.sessionDigests.size.toString(), "receipt_rows" to content.receiptDigests.size.toString(),
            "revision_rows" to content.revisionDigests.size.toString(), "event_rows" to content.eventDigests.size.toString(),
            "head" to to.head.hex))
        probe?.invoke(CrashPoint.DURING_TRANSACTION)
    }

    private fun unchanged(anchor: ReferenceAnchor): Boolean = try {
        store.inTransaction { dataVersionNow() == dataVersion && ledgerTail() == anchor }
    } catch (_: MarketStorageException) { false }

    private fun clear(prepared: TrustedReference): Boolean {
        val cleared = prepared.next(pending = null)
        if (references.replace(prepared, cleared) != ReferenceWrite.WRITTEN) return false
        reference = cleared
        publish()
        return true
    }

    /**
     * Reads inside one transaction that is the state last verified plus this owner's own commits. null: the dataset
     * cannot be relied on for writing, or another connection committed, which halts this owner.
     */
    @Synchronized internal fun <T : Any> plan(block: (MarketDatasetStore) -> T): T? {
        if (closed || violation != null || halted || reference.pending != null || reference.review != null) return null
        var moved = false
        val result = try {
            store.inTransaction {
                if (dataVersionNow() != dataVersion || ledgerTail() != reference.anchor) { moved = true; null }
                else block(store)
            }
        } catch (failure: MarketStorageException) {
            if (failure.code != MarketStorageError.SQL_BUSY) throw failure
            null
        }
        if (moved) halt()
        return result
    }

    /** The next event number of a session, from verified rows. Inside [plan] or [records]. */
    internal fun nextEventNumber(store: MarketDatasetStore, session: IngestSessionId): Long =
        store.query("SELECT COUNT(*) AS amount FROM session_events WHERE session_id=?", listOf(session.value))
            .single().number("amount")

    @Synchronized fun isCollecting(session: IngestSessionId): Boolean = session in collecting

    /** Examines the pending operation against verified durable facts. It changes nothing. */
    @Synchronized fun reconcile(): ReconciliationReport {
        fun report(outcome: ReconciliationOutcome, pending: PendingOperation? = null, revision: Long? = null,
            violation: MarketTrustFailure? = null) = ReconciliationReport(outcome, pending?.operationId, revision,
            pending?.sessionId, pending?.firstSequence, pending?.receiptDigests?.size ?: 0, violation)
        if (closed) return report(ReconciliationOutcome.STILL_UNRESOLVED)
        val stored = adopt()
            ?: return report(ReconciliationOutcome.INTEGRITY_FAILURE, violation = violation).also { publish() }
        val pending = stored.pending
        val result = try {
            store.inTransaction {
                when (val audit = LedgerAudit(store::query, capacity.generations).run(stored)) {
                    is AuditResult.Broken -> {
                        violation = audit.violation
                        report(ReconciliationOutcome.INTEGRITY_FAILURE, pending, stored.revision, audit.violation)
                    }
                    is AuditResult.Sound -> when {
                        pending == null -> report(ReconciliationOutcome.NOTHING_PENDING, null, stored.revision)
                        !expected(pending, audit.operationApplied) -> {
                            violation = MarketTrustFailure.EVIDENCE_ALTERED
                            report(ReconciliationOutcome.INTEGRITY_FAILURE, pending, stored.revision, violation)
                        }
                        audit.operationApplied -> report(ReconciliationOutcome.CONFIRMED_COMMITTED, pending, stored.revision)
                        else -> report(ReconciliationOutcome.CONFIRMED_NOT_COMMITTED, pending, stored.revision)
                    }
                }
            }
        } catch (_: MarketStorageException) { report(ReconciliationOutcome.STILL_UNRESOLVED, pending, stored.revision) }
        publish()
        return result
    }

    /**
     * The receipt range and digests the operation announced, checked on their own: all of them stored under its
     * generation with their expected positions when applied, and none of its positions taken when not.
     */
    private fun expected(pending: PendingOperation, applied: Boolean): Boolean {
        val content = LedgerContent.digestOf(pending.sessionDigests, pending.receiptDigests, pending.revisionDigests,
            pending.eventDigests)
        if (content != pending.contentDigest) return false
        val first = pending.firstSequence ?: return true
        val session = checkNotNull(pending.sessionId).value
        val range = listOf(session, first.toString(), (first + pending.receiptDigests.size - 1).toString())
        // The audit in this transaction already read these rows exactly.
        val stored = store.query("SELECT envelope_fp,generation FROM raw_receipts WHERE session_id=? AND sequence>=? " +
            "AND sequence<=? ORDER BY sequence", range)
        if (!applied) return stored.isEmpty()
        val water = store.highWaterWithin(checkNotNull(pending.sessionId))?.value
        return stored.map { it["envelope_fp"] } == pending.receiptDigests.map { it.hex } &&
            stored.all { it["generation"] == pending.target.generation.toString() } &&
            water == first + pending.receiptDigests.size - 1
    }

    /**
     * The deliberate continuation after a reconciliation: applies exactly what [report] established, after establishing
     * it again. A confirmed commit advances the anchor; a confirmed absence drops the pending operation.
     */
    @Synchronized fun resolve(report: ReconciliationReport): ResolveOutcome {
        if (report.outcome != ReconciliationOutcome.CONFIRMED_COMMITTED &&
            report.outcome != ReconciliationOutcome.CONFIRMED_NOT_COMMITTED &&
            report.outcome != ReconciliationOutcome.NOTHING_PENDING) return ResolveOutcome.NOT_PERMITTED
        if (reconcile() != report) return ResolveOutcome.CHANGED
        val stored = reference
        val pending = stored.pending
        if (pending != null) {
            val anchor = if (report.outcome == ReconciliationOutcome.CONFIRMED_COMMITTED) pending.target else stored.anchor
            val next = stored.next(anchor = anchor, pending = null)
            if (references.replace(stored, next) != ReferenceWrite.WRITTEN) return ResolveOutcome.REFERENCE_NOT_WRITTEN
            reference = next
        }
        halted = false
        // Whatever this owner was collecting is not continued: it must be recovered like any interrupted session.
        collecting.clear()
        verify()
        return ResolveOutcome.RESOLVED
    }

    /** A collector gave this session up without recording its end: it now needs recovery like any interrupted one. */
    @Synchronized internal fun release(session: IngestSessionId) {
        if (collecting.remove(session)) publish()
    }

    /**
     * Records every session that never ended, and that nothing is collecting into, as interrupted. A deliberate step;
     * nothing is resumed.
     */
    @Synchronized fun recoverInterruptedSessions(at: MarketTimestamp): RecoveryOutcome {
        val recovered = ArrayList<IngestSessionId>()
        publish()
        for (session in open.filter { it !in collecting }) {
            val number = try { store.inTransaction { nextEventNumber(store, session) } }
            catch (_: MarketStorageException) { return RecoveryOutcome.Refused(publish(), recovered) }
            val event = SessionEvent(session, number, SessionEventKind.INTERRUPTED, at, "interrupted-v1;by=recovery")
            if (commit(DurableOperation(OperationKind.SESSION_RECOVERY, session, events = listOf(event))) !is CommitOutcome.Committed) {
                return RecoveryOutcome.Refused(publish(), recovered)
            }
            recovered += session
        }
        return if (closed || violation != null || halted || reference.pending != null)
            RecoveryOutcome.Refused(publish(), recovered) else RecoveryOutcome.Recovered(recovered)
    }

    /** Records that nothing more may be written until a person reviews the dataset. false: it could not be recorded. */
    @Synchronized fun requireReview(reason: ReviewReason, session: IngestSessionId?): Boolean {
        if (closed) return false
        if (reference.review != null) return true
        val next = reference.next(review = ReviewRequirement(reason, session))
        val written = try { references.replace(reference, next) } catch (failure: Throwable) { halt(); throw failure }
        if (written != ReferenceWrite.WRITTEN) { halt(); return false }
        reference = next
        publish()
        return true
    }

    /** Clears a review requirement, only on a dataset that verifies with nothing else unresolved. */
    @Synchronized fun acknowledgeReview(): Boolean {
        val status = verify()
        if (status.state != DurableState.REVIEW_REQUIRED || open.isNotEmpty()) return false
        val next = reference.next(review = null)
        if (references.replace(reference, next) != ReferenceWrite.WRITTEN) return false
        reference = next
        publish()
        return true
    }

    /**
     * Every session as the dataset records it. null: the dataset is not in a verified state that can be read, which
     * includes an unresolved operation.
     */
    @Synchronized fun records(): List<DurableSessionRecord>? {
        if (closed || violation != null || halted || reference.pending != null) return null
        var moved = false
        val result = try {
            store.inTransaction {
                if (dataVersionNow() != dataVersion || ledgerTail() != reference.anchor) { moved = true; null }
                else store.strictRows("ingest_sessions", "ORDER BY ingest_sessions.session_id")
                    .map { record(IngestSessionId(it.text("session_id"))) }
            }
        } catch (_: MarketStorageException) { null }
        if (moved) halt()
        return result
    }

    private fun record(session: IngestSessionId): DurableSessionRecord {
        val events = store.strictRows("session_events", "WHERE session_id=? ORDER BY session_events.event_number",
            listOf(session.value))
        fun kind(row: Map<String, String?>) = SessionEventKind.valueOf(row.text("kind"))
        val started = events.firstOrNull { kind(it) == SessionEventKind.STARTED }
        val ended = events.lastOrNull { kind(it).terminal }
        val diagnosed = events.lastOrNull {
            kind(it) == SessionEventKind.CHECKPOINT || kind(it) == SessionEventKind.STOPPED ||
                kind(it) == SessionEventKind.FAILED || kind(it) == SessionEventKind.ROTATED
        }
        val water = store.highWaterWithin(session)?.value
        fun latest(prefix: String) = store.strictRows("raw_receipts", "WHERE session_id=? ORDER BY " +
            "raw_receipts.${prefix}_sec DESC,raw_receipts.${prefix}_nano DESC LIMIT 1", listOf(session.value))
            .singleOrNull()?.timestamp(prefix)
        return DurableSessionRecord(session,
            started?.let { SessionScope.decode(it.text("detail")) }, ended?.let(::kind),
            (started ?: events.firstOrNull())?.timestamp("claimed") ?: MarketTimestamp(0, 0),
            ended?.timestamp("claimed"), events.any { kind(it) == SessionEventKind.ACTIVATED },
            water?.let { it + 1 } ?: 0L, water, latest("received"), latest("available"),
            diagnosed?.let { DurableDiagnostics.decode(it.text("detail")) },
            diagnosed != null && kind(diagnosed).terminal && diagnosed === ended,
            events.any { kind(it) == SessionEventKind.CONNECTION_LOST })
    }

    @Synchronized override fun close() {
        if (closed) return
        closed = true
        publish()
        try { store.close() } finally { lease.close() }
    }

    companion object {
        /**
         * Creates a new dataset: first the reference, then the database. An interrupted creation, a reference still at
         * its first version beside no database or an empty one, may be completed. A database found without a reference is
         * never adopted.
         */
        internal fun create(storage: DurableDatasetStorage, references: TrustedReferenceStore, lock: OwnershipLock,
            datasetId: DatasetId, origin: DatasetOrigin = DatasetOrigin.NATIVE,
            capacity: DurableCapacity = DurableCapacity()): DurableOpen {
            val lease = lock.tryAcquire() ?: return DurableOpen.Refused(DurableRefusal.OWNED_ELSEWHERE)
            var handedOver = false
            try {
                val initial = TrustedReference(datasetId, origin, MarketDatasetSchemaV2.fingerprint, 1, 0,
                    ReferenceAnchor(0, CommitLedger.genesis(datasetId, MarketDatasetSchemaV2.FORMAT,
                        MarketDatasetSchemaV2.fingerprint, origin)))
                when (val loaded = references.load()) {
                    ReferenceLoad.Missing -> {
                        if (storage.exists()) return DurableOpen.Refused(DurableRefusal.REFERENCE_MISSING)
                        if (references.create(initial) != ReferenceWrite.WRITTEN) {
                            return DurableOpen.Refused(DurableRefusal.STORAGE_FAILURE)
                        }
                    }
                    is ReferenceLoad.Unverifiable -> return DurableOpen.Refused(DurableRefusal.REFERENCE_UNUSABLE)
                    is ReferenceLoad.Loaded -> if (loaded.reference != initial) {
                        return DurableOpen.Refused(DurableRefusal.ALREADY_EXISTS)
                    }
                }
                val store = try {
                    // Opens an empty database as V2; any other content is refused and left as it is.
                    MarketDatasetStore.open(storage.connect(create = true), datasetId, MarketStorageFormat.V2,
                        mapOf("origin" to origin.name), create = true)
                } catch (failure: MarketStorageException) { return DurableOpen.Refused(refusal(failure.code)) }
                catch (_: Exception) { return DurableOpen.Refused(DurableRefusal.STORAGE_FAILURE) }
                return owned(store, references, lease, initial, capacity)
                    .also { handedOver = it is DurableOpen.Opened }
            } finally { if (!handedOver) lease.close() }
        }

        /** Opens an existing dataset for writing. It verifies; it never creates, repairs or resolves anything. */
        internal fun open(storage: DurableDatasetStorage, references: TrustedReferenceStore, lock: OwnershipLock,
            datasetId: DatasetId, capacity: DurableCapacity = DurableCapacity()): DurableOpen {
            val lease = lock.tryAcquire() ?: return DurableOpen.Refused(DurableRefusal.OWNED_ELSEWHERE)
            var handedOver = false
            try {
                val reference = when (val loaded = references.load()) {
                    ReferenceLoad.Missing -> return DurableOpen.Refused(
                        if (storage.exists()) DurableRefusal.REFERENCE_MISSING else DurableRefusal.DATABASE_MISSING)
                    is ReferenceLoad.Unverifiable -> return DurableOpen.Refused(DurableRefusal.REFERENCE_UNUSABLE)
                    is ReferenceLoad.Loaded -> loaded.reference
                }
                if (reference.datasetId != datasetId) return DurableOpen.Refused(DurableRefusal.WRONG_DATASET)
                if (!storage.exists()) return DurableOpen.Refused(DurableRefusal.DATABASE_MISSING)
                val store = try {
                    MarketDatasetStore.open(storage.connect(create = false), datasetId, MarketStorageFormat.V2,
                        mapOf("origin" to reference.origin.name), create = false)
                } catch (failure: MarketStorageException) { return DurableOpen.Refused(refusal(failure.code)) }
                catch (_: Exception) { return DurableOpen.Refused(DurableRefusal.STORAGE_FAILURE) }
                return owned(store, references, lease, reference, capacity)
                    .also { handedOver = it is DurableOpen.Opened }
            } finally { if (!handedOver) lease.close() }
        }

        private fun owned(store: MarketDatasetStore, references: TrustedReferenceStore, lease: AutoCloseable,
            reference: TrustedReference, capacity: DurableCapacity): DurableOpen {
            val acquired = reference.next(ownerEpoch = reference.ownerEpoch + 1)
            var handedOver = false
            try {
                if (references.replace(reference, acquired) != ReferenceWrite.WRITTEN) {
                    return DurableOpen.Refused(DurableRefusal.STORAGE_FAILURE)
                }
                val dataset = DurableDataset(reference.datasetId, reference.origin, store, references, lease, acquired,
                    capacity)
                dataset.verify()
                handedOver = true
                return DurableOpen.Opened(dataset)
            } finally { if (!handedOver) store.close() }
        }

        private fun refusal(code: MarketStorageError) = when (code) {
            MarketStorageError.WRONG_DATASET -> DurableRefusal.WRONG_DATASET
            MarketStorageError.UNSUPPORTED_SCHEMA, MarketStorageError.INCOMPATIBLE_SCHEMA -> DurableRefusal.INCOMPATIBLE
            MarketStorageError.SQL_BUSY -> DurableRefusal.STORAGE_BUSY
            else -> DurableRefusal.STORAGE_FAILURE
        }

        /** Read access to a V2 dataset: every read is authenticated against the reference first. */
        internal fun openReader(storage: DurableDatasetStorage, references: TrustedReferenceSource,
            datasetId: DatasetId, capacity: DurableCapacity = DurableCapacity()): MarketReaderOpen =
            MarketDatasetReader.open(storage.readSource(), datasetId, MarketStorageFormat.V2,
                TrustedReadGate(references, datasetId, capacity.generations))
    }
}
