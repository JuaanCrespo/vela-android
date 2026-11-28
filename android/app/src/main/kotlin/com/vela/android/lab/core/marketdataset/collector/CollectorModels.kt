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
 */
data class CollectorLimits(
    val maxQueuedFrames: Int = 64,
    val maxQueuedChars: Int = 262_144,
    val maxRecordedEvents: Int = 4_096,
    val maxAcceptedReceipts: Int = 4_096,
    val maxSessions: Int = 64,
) {
    init {
        require(maxQueuedFrames in 1..64 && maxQueuedChars in 1..262_144 && maxRecordedEvents in 1..4_096 &&
            maxAcceptedReceipts in 1..4_096 && maxSessions in 1..64)
    }
}

/** One transport delivery with caller-supplied clocks. Its text is never echoed. */
data class CollectorInput(val text: String, val receivedAt: MarketTimestamp, val availableAt: MarketTimestamp) {
    override fun toString(): String = "CollectorInput(chars=${text.length}, receivedAt=$receivedAt, availableAt=$availableAt)"
}

enum class CollectorOfferStatus { QUEUED, OVERFLOW, FRAME_TOO_LARGE, SESSION_CAPACITY, NOT_COLLECTING }

/** ordinal is the transport order, not a durable sequence. QUEUED is not an acknowledgement. */
data class CollectorOffer(val ordinal: Long, val status: CollectorOfferStatus)

enum class CollectorFrameDisposition { COMMITTED, CONTROL, REJECTED }

/** Only COMMITTED acknowledges persistence; firstSequence is present only then. */
data class CollectorFrameResult(val ordinal: Long, val disposition: CollectorFrameDisposition,
    val reason: QualityReason?, val receipts: Int, val firstSequence: Long?)

data class CollectorDiagnostic(val ordinal: Long, val at: MarketTimestamp, val reason: QualityReason)

/**
 * In-memory totals that only increase. Every offered input is in exactly one of: committed, control,
 * rejected, overflow, discarded, outside collection, or still pending.
 */
data class CollectorCounters(val offered: Long, val committedFrames: Long, val controlFrames: Long,
    val rejectedFrames: Long, val overflowFrames: Long, val discardedFrames: Long, val outsideCollectionFrames: Long,
    val acceptedReceipts: Long, val connectionInterruptions: Long, val providerErrors: Long, val unrecordedEvents: Long)

/** diagnostics: refused or irregular input. events: connection and termination events, in the order recorded. */
data class CollectorSessionSnapshot(val sessionId: IngestSessionId, val state: CollectorState,
    val startedAt: MarketTimestamp, val activatedAt: MarketTimestamp?, val endedAt: MarketTimestamp?,
    val failure: QualityReason?, val nextSequence: Long, val pendingFrames: Int, val counters: CollectorCounters,
    val diagnostics: List<CollectorDiagnostic>, val events: List<ObservedSignal>)

enum class CollectorTransition { APPLIED, REJECTED_INVALID_STATE, REJECTED_PENDING_INPUT }

data class CollectorStop(val transition: CollectorTransition, val frames: List<CollectorFrameResult>)

enum class CollectorStartRejection {
    ACTIVE_SESSION, COLLECTOR_CAPACITY, SOURCE_MISMATCH, INVALID_SCOPE, SESSION_ID_REUSED,
    SESSION_ID_ALREADY_PERSISTED, STORAGE_UNAVAILABLE,
}

sealed class CollectorStart {
    data class Started(val session: OfflineCollectorSession) : CollectorStart()
    data class Rejected(val reason: CollectorStartRejection) : CollectorStart()
}
