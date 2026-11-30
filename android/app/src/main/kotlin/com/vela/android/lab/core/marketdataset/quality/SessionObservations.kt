package com.vela.android.lab.core.marketdataset.quality

import com.vela.android.lab.core.marketdataset.domain.*

/**
 * Input of the evaluator: bounded, payload-free records produced by a collector session.
 *
 * Two orders are kept apart. A time is what an input or a caller claimed; clocks can be wrong. A position is the
 * causal order in which the session observed things, assigned by the session and never read from a clock. Positions
 * are null only for records assembled without a session: those are placed by their claimed time alone.
 */
enum class ObservedDisposition {
    PENDING, COMMITTED, CONTROL, REJECTED, RECONCILIATION,
    /** Whether the delivery is stored is unknown: neither committed nor refused. */
    UNCONFIRMED,
}

enum class ObservedEvidenceKind { NEW_BAR, BAR_CORRECTION, DUPLICATE_BAR, NON_BAR }

data class ObservedReceipt(val sequence: Long, val symbol: String, val kind: ObservedEvidenceKind,
    val eventTime: MarketTimestamp, val availableAt: MarketTimestamp, val outOfOrder: Boolean = false)

/** A minute a rejected frame was about. Present only when the frame could be read that far. */
data class ObservedBarSlot(val symbol: String, val startTime: MarketTimestamp)

/**
 * One delivery. claimedAt and earliestClaimedAt are the later and the earlier of the receipt time and availability it
 * declared, exactly as declared: accepted or pending input belongs to a cutoff from claimedAt, while a refused delivery,
 * or one that reported a provider error, is never left out of a cutoff that reaches either time. decidedAt differs from
 * claimedAt only for input discarded by a subsequent termination, whose claimed time it takes when later: at cutoffs in
 * between, that input was still pending. position is when the delivery was observed, decisionPosition where its outcome
 * belongs (the delivery itself, or the termination that discarded it) and decisionKnownAt when the outcome was
 * recorded: an observation boundary before it sees the delivery as pending. availabilityRegression was known when the
 * delivery was observed, regressedWhenDecided when it was decided. rejectedBarsTruncated: the frame named more refused
 * minutes than rejectedBars retains.
 */
data class ObservedFrame(val claimedAt: MarketTimestamp, val disposition: ObservedDisposition,
    val reason: QualityReason? = null, val receipts: List<ObservedReceipt> = emptyList(),
    val rejectedBars: List<ObservedBarSlot> = emptyList(), val clockRegression: Boolean = false,
    val decidedAt: MarketTimestamp = claimedAt, val availabilityRegression: Boolean = false,
    val rejectedBarsTruncated: Boolean = false, val position: Long? = null, val decisionPosition: Long? = position,
    val decisionKnownAt: Long? = position, val regressedWhenDecided: Boolean = false,
    val earliestClaimedAt: MarketTimestamp = claimedAt)

enum class ObservedSignalKind {
    CONNECTION_LOST, CONNECTION_RECOVERED, PROVIDER_ERROR, SESSION_INTERRUPTED, SESSION_FAILED,
    /** The session ended while its writer was blocked pending reconciliation. */
    RECONCILIATION_PENDING,
}

/** at is claimed; position is the delivery or operation it belongs to and knownAt when it was recorded. */
data class ObservedSignal(val at: MarketTimestamp, val kind: ObservedSignalKind, val position: Long? = null,
    val knownAt: Long? = position)

/**
 * firstUnrecordedAt: the earliest time claimed by input or a signal that did not fit the bounded log, and
 * firstUnrecordedPosition the first position that was lost. endedPosition places the end causally and endedKnownAt
 * is when the session recorded it.
 */
data class SessionQualityInput(
    val sessionId: IngestSessionId,
    val source: MarketSourceIdentity,
    val assetClass: DatasetAssetClass,
    val symbols: List<String>,
    val startedAt: MarketTimestamp,
    val activatedAt: MarketTimestamp?,
    val endedAt: MarketTimestamp?,
    val frames: List<ObservedFrame>,
    val signals: List<ObservedSignal>,
    val firstUnrecordedAt: MarketTimestamp? = null,
    val activatedPosition: Long? = null,
    val endedPosition: Long? = null,
    val endedKnownAt: Long? = endedPosition,
    val firstUnrecordedPosition: Long? = null,
    /** Processing failed closed while deciding input, so the observations are not complete. */
    val processingAborted: Boolean = false,
)
