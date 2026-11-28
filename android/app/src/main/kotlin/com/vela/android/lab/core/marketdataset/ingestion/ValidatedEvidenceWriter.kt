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

enum class SessionAvailability { UNUSED, ALREADY_PERSISTED, UNAVAILABLE }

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
    PERSISTENCE_UNCONFIRMED(true),
}

sealed class EvidenceWriteResult {
    /** The only successful acknowledgement: every element of the frame is durably committed. */
    class Committed(receipts: List<AcknowledgedReceipt>) : EvidenceWriteResult() {
        val receipts: List<AcknowledgedReceipt> = frozenList(receipts)
    }
    /** contentAlreadyStored: the same content exists under an earlier receipt; this receipt is still not stored. */
    data class Rejected(val rejection: EvidenceRejection, val contentAlreadyStored: Boolean = false) : EvidenceWriteResult()
}

/**
 * The only write capability a collector receives: wire text plus explicit receipt coordinates.
 * It has no parameter for a raw envelope, a canonical revision, a storage batch or a replay claim.
 */
interface ValidatedEvidenceWriter {
    val config: DatasetAdapterConfig
    /** Read-only. UNUSED only when no durable receipt exists for this session identity. */
    fun sessionAvailability(session: IngestSessionId): SessionAvailability
    fun inspect(text: String, receivedAt: MarketTimestamp, availableAt: MarketTimestamp): FrameInspection
    /** One frame, all or nothing. Element i receives sequence firstSequence + i. */
    fun write(session: IngestSessionId, firstSequence: IngestSequence, inputOrdinal: Int, text: String,
        receivedAt: MarketTimestamp, availableAt: MarketTimestamp): EvidenceWriteResult
}
