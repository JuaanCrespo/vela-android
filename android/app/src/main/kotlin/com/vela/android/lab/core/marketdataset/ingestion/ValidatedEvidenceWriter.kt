package com.vela.android.lab.core.marketdataset.ingestion

import com.vela.android.lab.core.marketdataset.domain.*

/** One transport element as the offline parser classifies it. Inspection writes nothing. */
sealed class InspectedElement {
    data class Market(val symbol: String, val type: RawMarketEventType, val eventTime: MarketTimestamp) : InspectedElement()
    data class Control(val kind: DatasetControlKind) : InspectedElement()
    data class Invalid(val reason: DatasetIngestionReason) : InspectedElement()
}

/** unreadable != null: not even the element count of the frame could be established. */
class FrameInspection(elements: List<InspectedElement>, val unreadable: DatasetIngestionReason? = null) {
    val elements: List<InspectedElement> = frozenList(elements)
}

enum class SessionAvailability {
    UNUSED, ALREADY_PERSISTED, UNAVAILABLE,
    /** The writer is blocked: an earlier outcome is unconfirmed or storage changed unasked. */
    RECONCILIATION_REQUIRED,
}

enum class AcknowledgedKind {
    /** First committed revision of a minute. */
    NEW_BAR,
    /** Provider update that produced a later revision. */
    BAR_CORRECTION,
    /** New receipt of equivalent content: stored as raw evidence, no new revision. Not an identical retry. */
    DUPLICATE_BAR,
    /** Quote or trade stored as raw evidence only. */
    NON_BAR,
}

data class AcknowledgedReceipt(val position: IngestPosition, val symbol: String, val type: RawMarketEventType,
    val eventTime: MarketTimestamp, val availableAt: MarketTimestamp, val kind: AcknowledgedKind)

/** Why a frame was not acknowledged. endsSession: the writer can no longer be trusted with this session. */
enum class EvidenceRejection(val endsSession: Boolean = false) {
    INVALID_INPUT,
    INVALID_TIMESTAMP,
    UNRESOLVED_PARENT,
    UPDATE_ORDERED_BEFORE_ORIGINAL,
    AMBIGUOUS_REVISION_ORDER,
    CONTRADICTORY_PROVIDER_CONTENT,
    ORIGINAL_REDELIVERED_AFTER_CORRECTION,
    SUPERSEDED_UPDATE_REDELIVERED,
    LATE_EVIDENCE_WOULD_REWRITE_COMMITTED,
    AMBIGUOUS_CROSS_SESSION_ORDER,
    BAR_HISTORY_CAPACITY,
    /** New evidence declares an availability earlier than evidence this writer already committed. */
    AVAILABILITY_CLOCK_REGRESSION,
    HISTORY_NOT_PROVABLE,
    PROVIDER_ID_CONFLICT,
    STORAGE_BUSY,
    /** Exactly these receipts were already stored: nothing new was written and it is not a new acknowledgement. */
    IDENTICAL_RECEIPT_RETRY(true),
    SESSION_SEQUENCE_CONFLICT(true),
    /** The writer evaluates each frame at a cutoff covering it, so this refusal means that contract is broken. */
    EVIDENCE_AFTER_CUTOFF(true),
    STORAGE_INTEGRITY(true),
    STORAGE_FAILURE(true),
    /** The outcome is unknown. A writer that returns Unconfirmed does not use this value. */
    PERSISTENCE_UNCONFIRMED(true),
    /** Refused without touching storage: an earlier outcome is unconfirmed or needs reconciliation. */
    RECONCILIATION_PENDING(true),
    /** A declared or event time lies beyond what the writer's trusted time admits. Nothing was stored or rewritten. */
    CLOCK_NOT_ADMITTED,
    /** The dataset has no room within what its verifiers accept. Nothing was stored. */
    DATASET_CAPACITY(true),
}

/** What is known about durable storage after a write. Unknown is never a rollback. */
enum class PersistenceOutcome {
    CONFIRMED_COMMIT,
    /** Something was committed that was not asked for. Known to have changed, not an acknowledgement. */
    CONFIRMED_STATE_CHANGE,
    /** Nothing of this write is stored: refused, rolled back, or an identical retry that inserted nothing. */
    CONFIRMED_ROLLBACK_OR_REJECTION,
    UNKNOWN_PERSISTENCE_OUTCOME,
}

sealed class EvidenceWriteResult {
    abstract val outcome: PersistenceOutcome

    /** The only successful acknowledgement: every element of the frame is durably committed. */
    class Committed(receipts: List<AcknowledgedReceipt>) : EvidenceWriteResult() {
        val receipts: List<AcknowledgedReceipt> = frozenList(receipts)
        override val outcome: PersistenceOutcome get() = PersistenceOutcome.CONFIRMED_COMMIT
    }
    /** contentAlreadyStored: the same content exists under an earlier receipt; this receipt is still not stored. */
    data class Rejected(val rejection: EvidenceRejection, val contentAlreadyStored: Boolean = false) : EvidenceWriteResult() {
        override val outcome: PersistenceOutcome get() = if (rejection == EvidenceRejection.PERSISTENCE_UNCONFIRMED)
            PersistenceOutcome.UNKNOWN_PERSISTENCE_OUTCOME else PersistenceOutcome.CONFIRMED_ROLLBACK_OR_REJECTION
    }
    /**
     * Something was committed, but not what was asked: some or all positions already existed. It is neither an
     * acknowledgement of the frame nor a rollback; the caller must reconcile against storage.
     */
    data class StateChanged(val insertedReceipts: Int, val insertedRevisions: Int) : EvidenceWriteResult() {
        override val outcome: PersistenceOutcome get() = PersistenceOutcome.CONFIRMED_STATE_CHANGE
    }
    /** Whether the frame is durable could not be established. It may be stored, in whole, or not at all. */
    object Unconfirmed : EvidenceWriteResult() {
        override val outcome: PersistenceOutcome get() = PersistenceOutcome.UNKNOWN_PERSISTENCE_OUTCOME
        override fun toString(): String = "Unconfirmed"
    }
}

/**
 * The only write capability a collector receives: wire text plus explicit receipt coordinates.
 * It has no parameter for a raw envelope, a canonical revision, a storage batch or a replay claim.
 *
 * Every implementation must block itself after an unknown outcome or a state change: from then on write refuses with
 * RECONCILIATION_PENDING without touching storage and sessionAvailability answers RECONCILIATION_REQUIRED. There is no
 * way to clear that block. It lives in memory and says nothing about another instance, process or restart.
 */
interface ValidatedEvidenceWriter {
    val config: DatasetAdapterConfig
    /** Read-only. UNUSED only when no durable receipt exists for this session identity and the writer is not blocked. */
    fun sessionAvailability(session: IngestSessionId): SessionAvailability
    fun inspect(text: String, receivedAt: MarketTimestamp, availableAt: MarketTimestamp): FrameInspection
    /** One frame, all or nothing. Element i receives sequence firstSequence + i. */
    fun write(session: IngestSessionId, firstSequence: IngestSequence, inputOrdinal: Int, text: String,
        receivedAt: MarketTimestamp, availableAt: MarketTimestamp): EvidenceWriteResult
}

/** One delivery of a batch: wire text and the receipt coordinates the caller declared. */
class EvidenceDelivery(val inputOrdinal: Int, val text: String, val receivedAt: MarketTimestamp,
    val availableAt: MarketTimestamp) {
    override fun toString(): String = "EvidenceDelivery(ordinal=$inputOrdinal, chars=${text.length})"
}

/** A writer that can commit several deliveries of one session in one atomic transaction. */
interface BatchEvidenceWriter : ValidatedEvidenceWriter {
    /** Receipts one batch may hold. A caller offers no more than this. */
    val maxBatchReceipts: Int

    /**
     * Deliveries are judged in order, each as [write] would judge it after the accepted ones before it. Accepted ones
     * take consecutive sequences from [firstSequence] and are committed together: all of them or none, so one unknown
     * commit makes every accepted delivery unconfirmed. A refused delivery takes no sequence.
     *
     * The answer has one entry per delivery. null: not attempted, because an earlier delivery ended the session, the
     * batch was full or the write was withdrawn before it was announced; nothing of it was stored.
     */
    fun writeBatch(session: IngestSessionId, firstSequence: IngestSequence,
        deliveries: List<EvidenceDelivery>): List<EvidenceWriteResult?>
}
