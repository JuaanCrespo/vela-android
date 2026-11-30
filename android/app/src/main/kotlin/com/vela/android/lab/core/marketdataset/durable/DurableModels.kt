package com.vela.android.lab.core.marketdataset.durable

import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.history.HistoryLimits
import com.vela.android.lab.core.marketdataset.integrity.*
import com.vela.android.lab.core.marketdataset.storage.*

/** Where a V2 dataset lives. exists() creates nothing; connect creates the database only when asked to. */
internal interface DurableDatasetStorage {
    fun exists(): Boolean
    fun connect(create: Boolean): MarketSqlConnection
    fun readSource(): MarketSqlReadSource
}

enum class DurableRefusal {
    ALREADY_EXISTS, DATABASE_MISSING,
    /** A database exists without a reference. It is never trusted on its own word. */
    REFERENCE_MISSING,
    REFERENCE_UNUSABLE, OWNED_ELSEWHERE, WRONG_DATASET, INCOMPATIBLE, STORAGE_BUSY, STORAGE_FAILURE,
}

sealed class DurableOpen {
    data class Opened(val dataset: DurableDataset) : DurableOpen()
    data class Refused(val reason: DurableRefusal) : DurableOpen()
}

enum class DurableState {
    /** Verified, nothing unresolved, no session left open. */
    READY,
    /** Verified, but a session of an earlier owner never ended. Recovery is required before another starts. */
    OPEN_SESSIONS,
    /** A write is recorded as pending, or this owner lost certainty about one. Reconciliation is required. */
    UNRESOLVED_OPERATION,
    /** Something requires a person's review before anything is written. */
    REVIEW_REQUIRED,
    /** The stored data does not match the trusted history. Nothing here can repair it. */
    INTEGRITY_VIOLATION,
    CLOSED,
}

data class DurableStatus(
    val state: DurableState,
    val violation: MarketTrustFailure?,
    val pendingOperation: MarketFingerprint?,
    val review: ReviewReason?,
    /** Sessions without a terminal event, including those this owner is collecting into. */
    val openSessions: List<IngestSessionId>,
    /** The anchored generation. */
    val generation: Long,
    /** Receipts in the verified dataset. null whenever the dataset is not verified: unknown, never zero. */
    val storedReceipts: Long? = null,
    /** The latest declared receipt time of a stored receipt, null when unknown or none. */
    val lastReceivedAt: MarketTimestamp? = null,
    /** This owner is inside the commit protocol: an operation is recorded as pending and being carried out. */
    val writing: Boolean = false,
    /** The verified dataset has no room for another session within what its verifiers accept. It stays readable. */
    val capacityExhausted: Boolean = false,
)

/** Why a commit that certainly stored nothing was not made. */
enum class CommitRefusal {
    REFERENCE_NOT_WRITTEN, STORAGE_BUSY, SEQUENCE_CONFLICT, STORAGE_REJECTED,
    /** A stop or an interruption withdrew the operation before it was announced. */
    WITHDRAWN,
    /** The operation does not fit, with the room its sessions need to end, in what the verifiers accept. */
    CAPACITY,
}

/**
 * What the verifiers of one dataset accept, which its writer never exceeds. The defaults are the verifiers' own maxima:
 * generations of the ledger audit; evidence rows and sessions of the whole-dataset history reads. Tests lower them and
 * nothing can raise them.
 *
 * generations: ledger entries, one per committed operation of any kind. After an operation, one entry must remain for
 * every session it leaves open, so that each can still be ended, or recovered after an unknown outcome; reconciliation,
 * review and ownership change only the reference and add no entry.
 *
 * evidenceRows: sessions, high water rows, receipts, revisions, lineage rows and quality flags. Session events are not
 * among them. sessions: registered sessions.
 */
internal data class DurableCapacity(
    val generations: Long = LedgerAudit.MAX_GENERATIONS,
    val evidenceRows: Long = HistoryLimits().maxVerifiedRows.toLong(),
    val sessions: Long = HistoryLimits().maxSessions.toLong(),
) {
    init {
        require(generations in 1..LedgerAudit.MAX_GENERATIONS && evidenceRows in 1..HistoryLimits().maxVerifiedRows &&
            sessions in 1..HistoryLimits().maxSessions)
    }
}

sealed class CommitOutcome {
    data class Committed(val generation: Long) : CommitOutcome()
    /** Confirmed: nothing of the operation is stored. */
    data class RolledBack(val reason: CommitRefusal) : CommitOutcome()
    /** Whether the operation is stored is not established. It stays recorded as pending until reconciled. */
    object Unknown : CommitOutcome() { override fun toString() = "Unknown" }
    /** Not attempted: the dataset does not accept it in its current state. */
    data class Refused(val status: DurableStatus) : CommitOutcome()
}

/** The rows one journaled operation adds. */
internal class DurableOperation(
    val kind: OperationKind,
    val sessionId: IngestSessionId?,
    val sessions: List<IngestSessionRegistration> = emptyList(),
    val receipts: List<RawMarketEventEnvelope> = emptyList(),
    val revisions: List<CanonicalMarketBar> = emptyList(),
    val events: List<SessionEvent> = emptyList(),
    /** For a session start that continues another: the session that may still be open. */
    val predecessor: IngestSessionId? = null,
)

/** The points at which a test interrupts the commit protocol. Nothing else observes them. */
internal enum class CrashPoint {
    BEFORE_PENDING, AFTER_PENDING, BEFORE_TRANSACTION, DURING_TRANSACTION, AFTER_COMMIT, BEFORE_ANCHOR, AFTER_ANCHOR,
}

enum class ReconciliationOutcome {
    NOTHING_PENDING, CONFIRMED_COMMITTED, CONFIRMED_NOT_COMMITTED,
    /** The facts could not be read, for example because the database is busy. */
    STILL_UNRESOLVED,
    INTEGRITY_FAILURE,
}

/** What verified durable facts say about the pending operation. Producing it changes nothing. */
data class ReconciliationReport(
    val outcome: ReconciliationOutcome,
    val operationId: MarketFingerprint?,
    /** The version of the reference that was examined. */
    val referenceRevision: Long?,
    val sessionId: IngestSessionId?,
    val firstSequence: Long?,
    val receiptCount: Int,
    val violation: MarketTrustFailure?,
)

enum class ResolveOutcome {
    RESOLVED,
    /** The facts no longer match the report: reconcile again. */
    CHANGED,
    /** The report establishes nothing that permits continuing. */
    NOT_PERMITTED,
    /** The reference could not be advanced; the operation stays pending. */
    REFERENCE_NOT_WRITTEN,
}

sealed class RecoveryOutcome {
    /** The sessions recorded as interrupted. */
    data class Recovered(val sessions: List<IngestSessionId>) : RecoveryOutcome()
    data class Refused(val status: DurableStatus, val recovered: List<IngestSessionId>) : RecoveryOutcome()
}
