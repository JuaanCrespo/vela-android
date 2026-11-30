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
    /** Storage changed in a way the session did not ask for; what it stored cannot be summarized. */
    PERSISTENCE_RECONCILIATION_REQUIRED(QualityCategory.STORAGE_CONFLICT),
    /** The receipt clock went backwards. The input may still be accepted. */
    CLOCK_REGRESSION(QualityCategory.TIMING),
    /** The availability clock went backwards. The input is refused: nothing may be placed before accepted evidence. */
    AVAILABILITY_CLOCK_REGRESSION(QualityCategory.TIMING),
    /** Accepted evidence whose event time is older than evidence already accepted: reported, not a loss. */
    OUT_OF_ORDER_EVENT(QualityCategory.TIMING, degrades = false),
    CONNECTION_INTERRUPTED(QualityCategory.CONNECTION),
    PROVIDER_ERROR(QualityCategory.CONNECTION),
    SESSION_INTERRUPTED(QualityCategory.LIFECYCLE),
    SESSION_FAILED(QualityCategory.LIFECYCLE),
    /** Claimed times contradict the order in which things were observed, beyond the clock regressions already counted. */
    OBSERVATION_ORDER_INCONSISTENT(QualityCategory.TIMING),
    /** Not stored: refused because an earlier write is unconfirmed or needs reconciliation. */
    RECONCILIATION_PENDING(QualityCategory.STORAGE_CONFLICT),
    /** Processing failed while input was being decided: what happened to it is not established. */
    PROCESSING_ABORTED(QualityCategory.LIFECYCLE),
    /** Refused because there was no usable trusted time to judge it with. */
    TRUSTED_TIME_UNAVAILABLE(QualityCategory.TIMING),
    RECEIPT_TIME_NOT_ADMITTED(QualityCategory.TIMING),
    AVAILABILITY_TIME_NOT_ADMITTED(QualityCategory.TIMING),
    EVENT_TIME_NOT_ADMITTED(QualityCategory.TIMING),
    /** The writer's own time check refused it. */
    CLOCK_NOT_ADMITTED(QualityCategory.TIMING),
    /** Not stored: the dataset has no room within what its verifiers accept. */
    DATASET_CAPACITY(QualityCategory.OVERFLOW),
}

data class QualityIssueCount(val reason: QualityReason, val count: Long)

/**
 * Possible explanations of a missing range. Only REJECTED_INPUT_FOR_INTERVAL identifies the missing minutes;
 * the NEARBY causes only coincide in receipt time. Without a verified market calendar nothing is classified
 * as a market closure.
 */
enum class GapCause {
    REJECTED_INPUT_FOR_INTERVAL, UNIDENTIFIED_REJECTION_NEARBY, OVERFLOW_NEARBY, CONNECTION_INTERRUPTION_NEARBY,
    /** Some refused minutes were not retained, so refused input may account for the range and cannot be ruled out. */
    REJECTION_DETAIL_TRUNCATED,
    UNEXPLAINED,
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
    val clockRegressions: Long, val availabilityRegressions: Long, val outOfOrderEvents: Long,
    val unresolvedRevisionFrames: Long, val storageConflictFrames: Long, val overflowFrames: Long,
    val connectionInterruptions: Long, val providerErrors: Long,
    /** Deliveries whose storage is unknown. They are not counted as committed or rejected. */
    val unconfirmedFrames: Long = 0)

enum class QualityLimitation {
    OBSERVATIONS_NOT_DURABLE, PROVIDER_COMPLETENESS_NOT_PROVEN, MARKET_CALENDAR_UNAVAILABLE,
    EDGES_OUTSIDE_OBSERVED_BARS_NOT_ASSESSED, FINALITY_NOT_ESTABLISHED, NO_TRADING_OR_TRAINING_AUTHORIZATION,
    NON_REAL_SOURCE_EXCLUDED_FROM_REAL_LEARNING, NON_BAR_DUPLICATES_NOT_EVALUATED, SESSION_OPEN,
    OBSERVATION_LOG_TRUNCATED,
    /** Refused frames named more minutes than were retained. Frame counts stay exact. */
    REJECTED_BAR_DETAIL_TRUNCATED,
    /** The cutoff is before the session start: there is nothing to evaluate. */
    SESSION_NOT_STARTED,
    /**
     * Claimed times do not say what had happened by the cutoff, so no count is given for it. Issues found in what
     * may belong to it are still listed.
     */
    HISTORICAL_ACCOUNTING_UNAVAILABLE,
    /** The observation boundary does not belong to the evaluated session: nothing is evaluated. */
    UNKNOWN_OBSERVATION_BOUNDARY,
    /** Receipt times and availability are taken as declared; no trusted clock admits or rejects them. */
    TIME_CLAIMS_NOT_VERIFIED,
    /** Processing failed closed: no count and no coverage can be trusted. */
    PROCESSING_ABORTED,
}

/**
 * Deterministic evaluation of one session at an observation boundary.
 *
 * cutoff == null: the current operational report, which accounts for every observation up to the boundary whatever
 * time it claims. Otherwise a historical report: the boundary as of that claimed time. Reports of one boundary and
 * cutoff are equal for ever; the same cutoff at a later boundary may differ.
 *
 * persisted == null: what was stored cannot be confirmed. observed == null: exact input counts are unknown.
 * Unknown is never expressed as zero. A cutoff before the session start leaves both null.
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
    val cutoff: MarketTimestamp?,
    val status: DatasetQualityStatus,
    val persisted: AcknowledgedEvidence?,
    val observed: ObservedInput?,
    val coverage: List<SymbolCoverage>,
    val issues: List<QualityIssueCount>,
    val limitations: List<QualityLimitation>,
    /** True when some refused minutes up to the cutoff were not retained. */
    val rejectedBarDetailTruncated: Boolean,
    /** The last causal position evaluated. null: every observation supplied. */
    val observationBoundary: Long? = null,
)
