package com.vela.android.lab.core.marketdataset.quality

import com.vela.android.lab.core.marketdataset.domain.*

/**
 * COMPLETE_WITHIN_OBSERVED_SCOPE speaks only about what this process received between the first and last
 * observed bar of each symbol. No status states provider completeness, prediction accuracy or profitability.
 */
enum class DatasetQualityStatus { UNKNOWN, NO_DATA, PARTIAL, DEGRADED, COMPLETE_WITHIN_OBSERVED_SCOPE }

enum class QualityCategory { REJECTED_INPUT, OVERFLOW, UNRESOLVED_REVISION, STORAGE_CONFLICT, TIMING, CONNECTION, LIFECYCLE }

/** Stable typed reasons. No payload text or exception message is ever attached. */
enum class QualityReason(val category: QualityCategory, val degrades: Boolean = true) {
    UNREADABLE_FRAME(QualityCategory.REJECTED_INPUT),
    INVALID_FIELD(QualityCategory.REJECTED_INPUT),
    UNSUPPORTED_PROVIDER_FIELDS(QualityCategory.REJECTED_INPUT),
    INVALID_TIMESTAMP(QualityCategory.REJECTED_INPUT),
    EVIDENCE_AFTER_CUTOFF(QualityCategory.REJECTED_INPUT),
    MIXED_CONTROL_AND_MARKET(QualityCategory.REJECTED_INPUT),
    SYMBOL_OUT_OF_SCOPE(QualityCategory.REJECTED_INPUT),
    INPUT_BEFORE_ACTIVATION(QualityCategory.REJECTED_INPUT),
    INPUT_AFTER_STOP(QualityCategory.REJECTED_INPUT),
    DISCARDED_AT_TERMINATION(QualityCategory.REJECTED_INPUT),
    FRAME_TOO_LARGE(QualityCategory.OVERFLOW),
    QUEUE_OVERFLOW(QualityCategory.OVERFLOW),
    SESSION_CAPACITY(QualityCategory.OVERFLOW),
    BAR_HISTORY_CAPACITY(QualityCategory.OVERFLOW),
    UNRESOLVED_PARENT(QualityCategory.UNRESOLVED_REVISION),
    UPDATE_ORDERED_BEFORE_ORIGINAL(QualityCategory.UNRESOLVED_REVISION),
    AMBIGUOUS_REVISION_ORDER(QualityCategory.UNRESOLVED_REVISION),
    CONTRADICTORY_PROVIDER_CONTENT(QualityCategory.UNRESOLVED_REVISION),
    ORIGINAL_REDELIVERED_AFTER_CORRECTION(QualityCategory.UNRESOLVED_REVISION),
    SUPERSEDED_UPDATE_REDELIVERED(QualityCategory.UNRESOLVED_REVISION),
    LATE_EVIDENCE_WOULD_REWRITE_COMMITTED(QualityCategory.UNRESOLVED_REVISION),
    AMBIGUOUS_CROSS_SESSION_ORDER(QualityCategory.UNRESOLVED_REVISION),
    HISTORY_NOT_PROVABLE(QualityCategory.STORAGE_CONFLICT),
    PROVIDER_ID_CONFLICT(QualityCategory.STORAGE_CONFLICT),
    STORAGE_BUSY(QualityCategory.STORAGE_CONFLICT),
    IDENTICAL_RECEIPT_RETRY(QualityCategory.STORAGE_CONFLICT),
    SESSION_SEQUENCE_CONFLICT(QualityCategory.STORAGE_CONFLICT),
    STORAGE_INTEGRITY(QualityCategory.STORAGE_CONFLICT),
    STORAGE_FAILURE(QualityCategory.STORAGE_CONFLICT),
    PERSISTENCE_UNCONFIRMED(QualityCategory.STORAGE_CONFLICT),
    CLOCK_REGRESSION(QualityCategory.TIMING),
    /** Accepted evidence whose event time is older than evidence already accepted: reported, not a loss. */
    OUT_OF_ORDER_EVENT(QualityCategory.TIMING, degrades = false),
    CONNECTION_INTERRUPTED(QualityCategory.CONNECTION),
    PROVIDER_ERROR(QualityCategory.CONNECTION),
    SESSION_INTERRUPTED(QualityCategory.LIFECYCLE),
    SESSION_FAILED(QualityCategory.LIFECYCLE),
}

data class QualityIssueCount(val reason: QualityReason, val count: Long)

/**
 * Possible explanations of a missing range. Only REJECTED_INPUT_FOR_INTERVAL identifies the missing minutes;
 * the NEARBY causes only coincide in receipt time. Without a verified market calendar nothing is classified
 * as a market closure.
 */
enum class GapCause {
    REJECTED_INPUT_FOR_INTERVAL, UNIDENTIFIED_REJECTION_NEARBY, OVERFLOW_NEARBY, CONNECTION_INTERRUPTION_NEARBY, UNEXPLAINED,
}

/** marketClosed == null: unknown. Policy V1 has no verified calendar, so it is always unknown. */
data class MissingMinuteRange(val firstMissingStart: MarketTimestamp, val lastMissingStart: MarketTimestamp,
    val minutes: Long, val causes: List<GapCause>, val marketClosed: Boolean? = null)

/** Interior coverage only: minutes before the first or after the last observed bar are not assessed. */
data class SymbolCoverage(val symbol: String, val observedMinutes: Long, val firstBarStart: MarketTimestamp?,
    val lastBarStart: MarketTimestamp?, val missing: List<MissingMinuteRange>)

/** Facts acknowledged by a committed storage transaction of this session. The report does not re-read the database. */
data class AcknowledgedEvidence(val receipts: Long, val newBars: Long, val lateUpdates: Long,
    val duplicateBarReceipts: Long, val nonBarReceipts: Long, val highestSequence: Long?)

/** Observations held only in process memory; they do not survive process death. */
data class ObservedInput(val dataFrames: Long, val committedFrames: Long, val controlFrames: Long, val rejectedFrames: Long,
    val pendingFrames: Long, val unsupportedProviderFieldFrames: Long, val invalidTimestampFrames: Long,
    val clockRegressions: Long, val outOfOrderEvents: Long, val unresolvedRevisionFrames: Long,
    val storageConflictFrames: Long, val overflowFrames: Long, val connectionInterruptions: Long, val providerErrors: Long)

enum class QualityLimitation {
    OBSERVATIONS_NOT_DURABLE, PROVIDER_COMPLETENESS_NOT_PROVEN, MARKET_CALENDAR_UNAVAILABLE,
    EDGES_OUTSIDE_OBSERVED_BARS_NOT_ASSESSED, FINALITY_NOT_ESTABLISHED, NO_TRADING_OR_TRAINING_AUTHORIZATION,
    NON_REAL_SOURCE_EXCLUDED_FROM_REAL_LEARNING, NON_BAR_DUPLICATES_NOT_EVALUATED, SESSION_OPEN,
    OBSERVATION_LOG_TRUNCATED,
}

/**
 * Deterministic evaluation of one session at a cutoff.
 * persisted == null: what was stored cannot be confirmed. observed == null: exact input counts are unknown.
 * Unknown is never expressed as zero.
 */
data class DatasetQualityReport(
    val policyVersion: QualityPolicyVersion,
    val sessionId: IngestSessionId,
    val source: MarketSourceIdentity,
    val assetClass: DatasetAssetClass,
    val symbols: List<String>,
    val startedAt: MarketTimestamp,
    val activatedAt: MarketTimestamp?,
    val endedAt: MarketTimestamp?,
    val cutoff: MarketTimestamp,
    val status: DatasetQualityStatus,
    val persisted: AcknowledgedEvidence?,
    val observed: ObservedInput?,
    val coverage: List<SymbolCoverage>,
    val issues: List<QualityIssueCount>,
    val limitations: List<QualityLimitation>,
)
