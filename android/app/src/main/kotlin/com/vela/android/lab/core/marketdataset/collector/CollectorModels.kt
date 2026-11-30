package com.vela.android.lab.core.marketdataset.collector

import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.quality.ObservedSignal
import com.vela.android.lab.core.marketdataset.quality.QualityReason

internal const val MAX_SESSION_SYMBOLS = 32

/** Explicit identity, provider, feed, source class and authorized symbols. Nothing is inferred from frames. */
data class CollectorSessionRequest(val sessionId: IngestSessionId, val source: MarketSourceIdentity,
    val assetClass: DatasetAssetClass, val symbols: List<String>)

/**
 * Collector capacities. Configuration may lower them, never raise them. The published ingestion limits
 * (frame, batch and 512-item history bounds) are unchanged and still apply.
 *
 * batched: a session meant for a [com.vela.android.lab.core.marketdataset.ingestion.BatchEvidenceWriter] may hold
 * more, because many deliveries are committed together. The defaults are the same either way.
 */
data class CollectorLimits(
    val maxQueuedFrames: Int = 64,
    val maxQueuedChars: Int = 262_144,
    val maxRecordedEvents: Int = 4_096,
    val maxAcceptedReceipts: Int = 4_096,
    val maxSessions: Int = 64,
    /** Refused minutes retained per session for gap attribution. Frame counts do not depend on it. */
    val maxRejectedBarSlots: Int = 4_096,
    val batched: Boolean = false,
) {
    init {
        require(maxQueuedFrames in 1..(if (batched) 512 else 64) &&
            maxQueuedChars in 1..(if (batched) 1_048_576 else 262_144) &&
            maxRecordedEvents in 1..(if (batched) 16_384 else 4_096) &&
            maxAcceptedReceipts in 1..(if (batched) 32_768 else 4_096) && maxSessions in 1..64 &&
            maxRejectedBarSlots in 1..4_096)
    }
}

/** One transport delivery with caller-supplied clocks. Its text is never echoed. */
data class CollectorInput(val text: String, val receivedAt: MarketTimestamp, val availableAt: MarketTimestamp) {
    override fun toString(): String = "CollectorInput(chars=${text.length}, receivedAt=$receivedAt, availableAt=$availableAt)"
}

enum class CollectorOfferStatus {
    QUEUED, OVERFLOW, FRAME_TOO_LARGE, SESSION_CAPACITY, NOT_COLLECTING,
    /** Trusted time does not admit a declared time, or there is no usable trusted time. */
    CLOCK_NOT_ADMITTED,
}

/** ordinal is the transport order, not a durable sequence. QUEUED is not an acknowledgement. */
data class CollectorOffer(val ordinal: Long, val status: CollectorOfferStatus)

/**
 * RECONCILIATION_REQUIRED: storage changed, but not as the frame asked. It is neither committed nor rolled back.
 * UNCONFIRMED: whether the frame is stored is unknown. It is neither committed nor rejected.
 * REJECTED: confirmed not stored by this delivery.
 */
enum class CollectorFrameDisposition { COMMITTED, CONTROL, REJECTED, RECONCILIATION_REQUIRED, UNCONFIRMED }

/**
 * Why a collector accepts nothing more: the session whose write is unconfirmed, changed storage unasked or met a
 * blocked writer, and that reason. It is set once, in memory, and nothing clears it.
 */
data class ReconciliationBarrier(val sessionId: IngestSessionId, val reason: QualityReason)

/** Only COMMITTED acknowledges persistence; firstSequence is present only then. */
data class CollectorFrameResult(val ordinal: Long, val disposition: CollectorFrameDisposition,
    val reason: QualityReason?, val receipts: Int, val firstSequence: Long?)

/** at is the later of the two times the input declared, which are kept exactly as given. */
data class CollectorDiagnostic(val ordinal: Long, val at: MarketTimestamp, val reason: QualityReason,
    val receivedAt: MarketTimestamp, val availableAt: MarketTimestamp)

/**
 * One point in a session's causal record: everything the session had observed up to it. It is assigned by the session,
 * never read from a clock. A report evaluated at one boundary stays equal whatever is observed afterwards. It belongs
 * to the session that captured it and lives in memory only.
 */
class ObservationBoundary internal constructor(
    internal val owner: Any,
    val sessionId: IngestSessionId,
    val through: Long,
    /** What the bounded log had already lost at this point. */
    internal val earliestUnrecordedAt: MarketTimestamp?,
    internal val firstUnrecordedPosition: Long?,
    /** Processing had already failed closed at this point. */
    internal val processingAborted: Boolean,
) {
    override fun toString(): String = "ObservationBoundary(${sessionId.value}, through=$through)"
}

/**
 * In-memory totals that only increase. Every offered input is in exactly one of: committed, control,
 * rejected, overflow, discarded, outside collection, requiring reconciliation, unconfirmed, aborted, or still pending.
 * committedFrames and acceptedReceipts count acknowledged writes only. aborted: processing failed while the delivery
 * was being decided, so nothing is claimed about it.
 */
data class CollectorCounters(val offered: Long, val committedFrames: Long, val controlFrames: Long,
    val rejectedFrames: Long, val overflowFrames: Long, val discardedFrames: Long, val outsideCollectionFrames: Long,
    val acceptedReceipts: Long, val connectionInterruptions: Long, val providerErrors: Long, val unrecordedEvents: Long,
    val reconciliationFrames: Long = 0, val unconfirmedFrames: Long = 0, val abortedFrames: Long = 0,
    /** A continuation that began with the connection already lost. Not an interruption of its own. */
    val inheritedInterruptions: Long = 0)

/** diagnostics: refused or irregular input. events: connection and termination events, in the order recorded. */
data class CollectorSessionSnapshot(val sessionId: IngestSessionId, val state: CollectorState,
    val startedAt: MarketTimestamp, val activatedAt: MarketTimestamp?, val endedAt: MarketTimestamp?,
    val failure: QualityReason?, val nextSequence: Long, val pendingFrames: Int, val counters: CollectorCounters,
    val diagnostics: List<CollectorDiagnostic>, val events: List<ObservedSignal>, val rejectedBarDetailTruncated: Boolean,
    val reconciliationBarrier: ReconciliationBarrier? = null, val processingAborted: Boolean = false)

enum class CollectorTransition { APPLIED, REJECTED_INVALID_STATE, REJECTED_PENDING_INPUT }

data class CollectorStop(val transition: CollectorTransition, val frames: List<CollectorFrameResult>)

enum class CollectorStartRejection {
    ACTIVE_SESSION, COLLECTOR_CAPACITY, SOURCE_MISMATCH, INVALID_SCOPE, SESSION_ID_REUSED,
    SESSION_ID_ALREADY_PERSISTED, STORAGE_UNAVAILABLE,
    /** This collector or its writer is blocked until what storage holds has been reconciled. */
    RECONCILIATION_REQUIRED,
    /** Admission is configured and there is no usable trusted time. */
    CLOCK_UNAVAILABLE,
}

sealed class CollectorStart {
    data class Started(val session: OfflineCollectorSession) : CollectorStart()
    data class Rejected(val reason: CollectorStartRejection) : CollectorStart()
}
